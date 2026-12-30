/*
 * TsRunner.groovy - the whole DataEngine workbook runner for JMeter, in one Groovy script.
 *
 * It is called from three JSR223 samplers in TsRunner.jmx (Parameters = init | step | report):
 *   init   (setUp thread group)    choose what to run (pop-up in the GUI, -J properties without one), read and validate
 *                                  appsettings.json + the instance workbook, build the queue of rows to run
 *   step   (inside a While loop)   run ONE step of the current row: build the request from the template, send it,
 *                                  check the response sheet, fill the sample so JMeter shows it under its own name
 *   report (tearDown thread group) summary, and where the history files are
 *
 * One thread, strictly sequential: testcases in workbook order, rows in sheet order, steps in sheet order.
 * HTTP and GraphQL steps are sent from here with the Apache HttpClient that ships with JMeter (no JMeter HTTP sampler involved; works on Java 8 and newer),
 * File steps and Script steps (Groovy instead of C#) run here too. No SQL.
 *
 * SCRIPT STEPS are Groovy (inline in stepconfig {"inline": "..."} or the template file). Available: vars (Map of the row's variables),
 * responses (Map of earlier responses), env, log, and TS.Text("column") / TS.Get / TS.Set. A `_column_` in the code becomes TS.Text("column"),
 * and a C#-style Runtime.Text("x") is rewritten to TS.Text("x"). The returned value is the step's output (Step.output in the response sheet).
 *
 * WORKBOOK LAYOUT THIS SCRIPT EXPECTS (taken from the history/editor code of TsTesttool-cluad; if a real workbook differs,
 * the "Validate" button says so, and everything that depends on a column name is in readModel() / ASSUMPTIONS below):
 *   config   : testcaseindex, testcase, stepname, steptype, enabled, templetsource, targeturl, verb, contenttype, wait, stepconfig (JSON)
 *              optional: timeout (seconds), stoponfailure
 *   request  : testcaseindex, testcase, dataid, then one column per variable (used as _variable_ in templates)
 *   response : testcaseindex, testcase, dataid, then assertion columns named  {verb}Step.path  (verb optional, default eq)
 *              optional extractvariable column: lines "name=Step.path"
 */
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Frame
import java.awt.GridLayout
import java.awt.event.ActionListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.border.TitledBorder
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.xssf.usermodel.XSSFWorkbook

// ---------------------------------------------------------------- ASSUMPTIONS (one place to change)
@Field final Set<String> RESERVED_COLS = ['runid', 'iteration', 'environment', 'testcaseindex', 'testcase', 'dataid', 'stepname', 'extractvariable'] as Set
@Field final Set<String> UNSUPPORTED_TYPES = ['sql', 'browser', 'actionmanual', 'wcf', 'soap'] as Set
@Field final int DEFAULT_TIMEOUT_SECONDS = 60
@Field final int CELL_LIMIT = 32000
@Field final String SECRET_KEYS = 'password|passwd|secret|token|authorization|apikey|api-key|x-api-key|cookie'

// ---------------------------------------------------------------- entry point
switch ((Parameters ?: '').toString().trim().toLowerCase()) {
    case 'init': tsInit(); break
    case 'step': tsStep(); break
    case 'report': tsReport(); break
    default: throw new IllegalArgumentException("TsRunner: set the sampler's Parameters to init, step or report (got '${Parameters}')")
}
return null

// ================================================================ small helpers
String P(String key, String dflt = '') {
    def v = props.getProperty(key)
    return (v == null || v.trim().isEmpty()) ? dflt : v.trim()
}

String lc(def s) { return (s ?: '').toString().trim().toLowerCase() }

String normIdx(def s) {
    String t = (s ?: '').toString().trim()
    return t.matches('-?\\d+\\.0+') ? t.substring(0, t.indexOf('.')) : t
}

File baseDir() {
    try { return new File(org.apache.jmeter.services.FileServer.getFileServer().getBaseDir()) } catch (Throwable ignore) { }
    return new File(P('ts.home', System.getProperty('user.dir')))
}

boolean guiAvailable() {
    String force = P('ts.gui', '')
    if (force.equalsIgnoreCase('false')) return false
    if (java.awt.GraphicsEnvironment.isHeadless()) return false
    if (force.equalsIgnoreCase('true')) return true
    try { return Class.forName('org.apache.jmeter.gui.GuiPackage').getMethod('getInstance').invoke(null) != null } catch (Throwable ignore) { return false }
}

void note(Map st, String level, String msg) {
    String line = "${LocalDateTime.now().format(DateTimeFormatter.ofPattern('HH:mm:ss.SSS'))} ${level.padRight(5)} ${msg}"
    if (st != null) st.logLines << line
    if (level == 'ERROR') log.error("TsRunner: ${msg}") else if (level == 'WARN') log.warn("TsRunner: ${msg}") else log.info("TsRunner: ${msg}")
}

String cap(def v) {
    String s = v == null ? '' : v.toString()
    return s.length() > CELL_LIMIT ? s.substring(0, CELL_LIMIT) + ' ...[cut]' : s
}

String safeName(String s) {
    String t = (s ?: '').replaceAll('[^A-Za-z0-9._-]+', '_')
    return t.length() > 60 ? t.substring(0, 60) : t
}

boolean isSecretKey(String name) {
    return Pattern.compile(SECRET_KEYS, Pattern.CASE_INSENSITIVE).matcher(name ?: '').find()
}

String maskSecrets(String text) {
    if (!text) return text ?: ''
    return text.replaceAll('(?i)("(?:' + SECRET_KEYS + ')"\\s*:\\s*)"[^"]*"', '$1"***"')
}

def readJson(File f) {
    String text = f.getText('UTF-8')
    if (text.startsWith('﻿')) text = text.substring(1)
    return new JsonSlurper().parseText(text)
}

def parseJson(String text) {
    try { return new JsonSlurper().parseText(text) } catch (Throwable ignore) { return null }
}

def jget(def map, String key) {
    if (!(map instanceof Map)) return null
    def hit = map.find { k, v -> k.toString().equalsIgnoreCase(key) }
    return hit?.value
}

String stringify(def v) {
    if (v == null) return ''
    if (v instanceof CharSequence) return v.toString()
    if (v instanceof Map || v instanceof Collection) return JsonOutput.toJson(v)
    if (v instanceof BigDecimal) return ((BigDecimal) v).stripTrailingZeros().toPlainString()
    return v.toString()
}

// ================================================================ app settings, instances, workbook
File findRoot(String hint) {
    List<File> candidates = []
    if (hint) candidates << new File(hint)
    File d = baseDir()
    for (int i = 0; i < 5 && d != null; i++, d = d.parentFile) { candidates << d; candidates << new File(d, 'TsTesttool-cluad'); candidates << new File(d, 'example') }
    return candidates.find { it.isDirectory() && suitesDir(it) != null }
}

// The folder with the test suites: 'Suites' (new name), or 'Instances' (old name).
File suitesDir(File root) {
    for (String n : ['Suites', 'Instances']) { File d = new File(root, n); if (d.isDirectory()) return d }
    return null
}

Map loadApp(File root) {
    Map app = [envs: [], raw: [:], warning: '']
    File f = new File(root, 'appsettings.json')
    if (f.isFile()) {
        try { def raw = readJson(f); if (raw instanceof Map) app.raw = raw } catch (Throwable t) { app.warning = "appsettings.json could not be read: ${t.message}" }
    }
    def list = jget(app.raw, 'Environments')
    if (list instanceof Collection) {
        list.each { e ->
            if (e instanceof Map) {
                def n = jget(e, 'Name') ?: jget(e, 'Id') ?: jget(e, 'Key')
                if (n) app.envs << [name: n.toString(), props: e]
            } else if (e != null) app.envs << [name: e.toString(), props: [:]]
        }
    } else if (list instanceof Map) {
        list.each { k, v -> app.envs << [name: k.toString(), props: (v instanceof Map ? v : [BaseUrl: v?.toString()])] }
    }
    if (!app.envs) app.envs = ['u', 't', 'pt'].collect { [name: it, props: [:]] }
    return app
}

Map envVariables(Map app, String env) {
    Map out = new TreeMap(String.CASE_INSENSITIVE_ORDER)
    def entry = app.envs.find { it.name.equalsIgnoreCase(env) }
    if (entry == null) return out
    entry.props.each { k, v ->
        if (v != null && !(v instanceof Map) && !(v instanceof Collection)) out[k.toString()] = v.toString()
        else if (v instanceof Map && k.toString().equalsIgnoreCase('variables')) v.each { k2, v2 -> if (v2 != null) out[k2.toString()] = v2.toString() }
    }
    return out
}

List<String> listInstances(File root) {
    File dir = suitesDir(root)
    if (dir == null) return []
    return dir.listFiles().findAll { it.isDirectory() && findWorkbook(it) != null }.collect { it.name }.sort { it.toLowerCase() }
}

File findWorkbook(File instanceDir) {
    List<File> all = (instanceDir.listFiles() ?: [] as File[]).findAll {
        it.isFile() && it.name.toLowerCase().endsWith('.xlsx') && !it.name.startsWith('~$') && !it.name.toLowerCase().contains('.backup.')
    }.sort { it.name.toLowerCase() }
    return all.find { it.name.equalsIgnoreCase('workbook.xlsx') } ?: all.find { it.name.equalsIgnoreCase(instanceDir.name + '.xlsx') } ?: (all ? all[0] : null)
}

String cellText(def cell, DataFormatter fmt, def evaluator) {
    if (cell == null) return ''
    try { return fmt.formatCellValue(cell, evaluator) } catch (Throwable t) {
        try { return fmt.formatCellValue(cell) } catch (Throwable t2) { return '' }
    }
}

Map readSheet(def wb, String name, DataFormatter fmt, def evaluator) {
    def sh = null
    for (int i = 0; i < wb.numberOfSheets; i++) if (wb.getSheetName(i).equalsIgnoreCase(name)) sh = wb.getSheetAt(i)
    if (sh == null) throw new IllegalStateException("The workbook has no '${name}' sheet.")
    int first = sh.getFirstRowNum()
    def hdr = sh.getRow(first)
    Map<Integer, String> cols = [:]
    List<String> headers = []
    if (hdr != null) for (int c = 0; c < hdr.getLastCellNum(); c++) {
        String t = cellText(hdr.getCell(c), fmt, evaluator).trim()
        if (t) { cols[c] = t; headers << t }
    }
    List<Map> rows = []
    for (int r = first + 1; r <= sh.getLastRowNum(); r++) {
        def row = sh.getRow(r)
        if (row == null) continue
        Map v = new TreeMap(String.CASE_INSENSITIVE_ORDER)
        boolean any = false
        cols.each { c, h ->
            String s = cellText(row.getCell(c), fmt, evaluator)
            v[h] = s
            if (!s.trim().isEmpty()) any = true
        }
        if (any) rows << [num: r + 1, v: v]
    }
    return [name: name, headers: headers, rows: rows]
}

Map readModel(File xlsx) {
    byte[] bytes = Files.readAllBytes(xlsx.toPath())     // a copy, so Excel keeping the file open is no problem
    def wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))
    try {
        DataFormatter fmt = new DataFormatter()
        def evaluator = wb.getCreationHelper().createFormulaEvaluator()
        Map config = readSheet(wb, 'config', fmt, evaluator)
        Map request = readSheet(wb, 'request', fmt, evaluator)
        Map response = readSheet(wb, 'response', fmt, evaluator)
        Map model = [file: xlsx, testcases: new LinkedHashMap(), requestRows: [], requestByNum: [:], responseRows: [:],
                     reqHeaders: request.headers, respHeaders: response.headers, problems: []]
        // config: a blank testcaseindex belongs to the testcase above it
        String curTc = null
        Map<String, String> names = [:]
        int order = 0
        config.rows.each { row ->
            Map v = row.v
            String tc = normIdx(v['testcaseindex'])
            if (tc) curTc = tc else tc = curTc
            if (tc == null) return
            String tcName = (v['testcase'] ?: '').trim()
            if (tcName) names[tc] = tcName
            String stepName = (v['stepname'] ?: '').trim()
            if (!stepName) return
            def entry = model.testcases[tc]
            if (entry == null) { entry = [idx: tc, name: '', steps: []]; model.testcases[tc] = entry }
            String typeRaw = (v['steptype'] ?: 'HTTP').trim()
            Map cfg = [:]
            String cfgText = (v['stepconfig'] ?: '').trim()
            String cfgError = null
            if (cfgText) {
                def parsed = parseJson(cfgText)
                if (parsed instanceof Map) cfg = parsed else cfgError = "stepconfig is not a JSON object"
            }
            String enabledText = lc(v['enabled'])
            String stopText = lc(v['stoponfailure'] ?: jget(cfg, 'stopOnFailure'))
            def timeout = (v['timeout'] ?: '').trim() ?: (jget(cfg, 'timeout') ?: jget(cfg, 'timeoutSeconds'))
            int wait = 0
            try { wait = ((v['wait'] ?: '').trim() ?: '0').toBigDecimal().intValue() } catch (Throwable ignore) { }
            entry.steps << [tc: tc, name: stepName, typeRaw: typeRaw, type: lc(typeRaw).replaceAll('[^a-z0-9]', ''), rowNum: row.num, order: ++order,
                            enabled: !(enabledText in ['false', '0', 'no', 'n']), template: (v['templetsource'] ?: '').trim(), url: (v['targeturl'] ?: '').trim(),
                            verb: (v['verb'] ?: '').trim(), ctype: (v['contenttype'] ?: '').trim(), wait: wait, cfgText: cfgText, cfg: cfg, cfgError: cfgError,
                            stop: stopText in ['true', '1', 'yes', 'y'], timeout: timeout,
                            assertOn: !(lc(v['assert']) in ['false', '0', 'no', 'n']),
                            ignoreEmpty: !(lc(v['ignoreempty']) in ['false', '0', 'no', 'n']),      // response sheet: blank expected cells are skipped (true) or checked as {empty} (false)
                            expectedStatus: (v['expectedstatus'] ?: '').trim().split('[,;\\s]+').findAll { it.matches('\\d{3}') }.collect { it as int },
                            hdrCols: config.headers.findAll { it.toLowerCase().startsWith('header_') && it.length() > 7 }.collectEntries { h -> [(h.substring(7)): (v[h] ?: '').trim()] }]
        }
        names.each { tc, n -> if (model.testcases[tc]) model.testcases[tc].name = n }
        model.testcases.each { tc, e -> if (!e.name) e.name = "Testcase ${tc}" }

        // request / response rows
        String reqTc = null
        request.rows.each { row ->
            String tc = normIdx(row.v['testcaseindex'])
            if (tc) reqTc = tc else tc = reqTc
            String id = (row.v['dataid'] ?: '').trim()
            Map r = [tc: tc, dataId: id, num: row.num, v: row.v]
            model.requestByNum[row.num] = r
            if (tc != null && id) model.requestRows << r
        }
        String respTc = null
        response.rows.each { row ->
            String tc = normIdx(row.v['testcaseindex'])
            if (tc) respTc = tc else tc = respTc
            String id = (row.v['dataid'] ?: '').trim()
            if (tc != null && id) model.responseRows["${tc}|${id.toLowerCase()}".toString()] = [tc: tc, dataId: id, num: row.num, v: row.v]
        }
        model.assertCols = response.headers.findAll { !RESERVED_COLS.contains(it.toLowerCase()) }
        return model
    } finally {
        wb.close()
    }
}

// ================================================================ validation
Map validateModel(Map model, File instanceDir, File root) {
    List<String> errors = [], warnings = []
    if (!model.testcases) errors << 'The config sheet has no testcases with steps.'
    Set<String> seenSteps = [] as Set
    model.testcases.each { tc, e ->
        e.steps.each { s ->
            String key = "${tc}|${s.name.toLowerCase()}"
            if (!seenSteps.add(key)) errors << "Testcase ${tc}: step name '${s.name}' is used twice (config row ${s.rowNum})."
            if (s.cfgError) errors << "Step '${s.name}' (config row ${s.rowNum}): ${s.cfgError}."
            if (s.enabled && UNSUPPORTED_TYPES.contains(s.type)) warnings << "Step '${s.name}' is type ${s.typeRaw}: the JMeter runner cannot run it, it will fail."
            else if (s.enabled && !(s.type in ['http', 'graphql', 'caseql', 'file', 'script', 'groovy'])) warnings << "Step '${s.name}': unknown step type '${s.typeRaw}', it will fail."
            if (s.enabled && s.template && !resolveFile(instanceDir, root, s.template)) errors << "Step '${s.name}' (config row ${s.rowNum}): template '${s.template}' was not found."
            if (s.enabled && s.type in ['http', 'graphql', 'caseql'] && !s.url) warnings << "Step '${s.name}' (config row ${s.rowNum}) has no targeturl."
        }
    }
    Set<String> seenRows = [] as Set
    model.requestRows.each { r ->
        if (!model.testcases[r.tc]) { warnings << "Request row ${r.num} belongs to testcase ${r.tc}, which has no steps."; return }
        if (!seenRows.add("${r.tc}|${r.dataId.toLowerCase()}")) errors << "Testcase ${r.tc}: dataid '${r.dataId}' is used twice in the request sheet (row ${r.num})."
        if (!model.responseRows.containsKey("${r.tc}|${r.dataId.toLowerCase()}".toString())) errors << "Testcase ${r.tc}, dataid '${r.dataId}' (request row ${r.num}) has no row in the response sheet."
    }
    Set<String> stepNames = model.testcases.values().collectMany { it.steps*.name*.toLowerCase() } as Set
    model.assertCols.each { h ->
        String ref = stripVerb(h).rest
        String stepName = ref.contains('.') ? ref.substring(0, ref.indexOf('.')) : ref
        if (!stepNames.contains(stepName.toLowerCase())) warnings << "Response column '${h}' names a step ('${stepName}') that is not in the config sheet."
    }
    return [errors: errors, warnings: warnings]
}

File resolveFile(File instanceDir, File root, String path) {
    if (!path) return null
    File abs = new File(path)
    List<File> tries = abs.isAbsolute() ? [abs] : [new File(instanceDir, path), new File(new File(instanceDir, 'Templates'), path), new File(root, path)]
    return tries.find { it.isFile() }
}

Map stripVerb(String header) {
    Matcher m = Pattern.compile('^\\{([^}]*)\\}(.*)$', Pattern.DOTALL).matcher(header ?: '')
    return m.matches() ? [verb: normVerb(m.group(1)), rest: m.group(2).trim()] : [verb: 'eq', rest: (header ?: '').trim()]
}

String normVerb(String v) {
    switch (lc(v)) {
        case 'eq': case 'equals': case 'equal': case 'is': case '=': case '==': return 'eq'
        case 'ne': case 'neq': case 'notequals': case 'notequal': case 'isnot': case '!=': case '<>': return 'ne'
        case 'contains': case 'has': case 'includes': return 'contains'
        case 'notcontains': case 'doesnotcontain': case 'hasnot': return 'notcontains'
        case 'startswith': case 'starts': return 'startswith'
        case 'endswith': case 'ends': return 'endswith'
        case 'regex': case 'matches': case 'match': return 'regex'
        case 'notregex': case 'notmatches': return 'notregex'
        case 'lt': case '<': return 'lt'
        case 'le': case 'lte': case '<=': return 'le'
        case 'gt': case '>': return 'gt'
        case 'ge': case 'gte': case '>=': return 'ge'
        case 'empty': case 'isempty': return 'empty'
        case 'notempty': case 'isnotempty': return 'notempty'
        case 'exists': case 'present': return 'exists'
        case 'notexists': case 'absent': case 'missing': return 'notexists'
        default: return lc(v)
    }
}

// ================================================================ choosing what to run
File lastFile() { return new File(baseDir(), 'ts-last-selection.properties') }

Map readLast() {
    Properties p = new Properties()
    File f = lastFile()
    if (f.isFile()) try { f.withInputStream { p.load(it) } } catch (Throwable ignore) { }
    Map rows = [:]
    p.stringPropertyNames().findAll { it.startsWith('rows.') }.each { k -> rows[k.substring(5)] = p.getProperty(k).split('\\|', -1).findAll { it } as List }
    return [root: p.getProperty('root'), instance: p.getProperty('instance'), env: p.getProperty('env'),
            tcs: p.getProperty('testcases') != null ? p.getProperty('testcases').split(',').findAll { it } as List : null, rows: rows]
}

void saveLast(Map sel) {
    try {
        Properties p = new Properties()
        p.setProperty('root', sel.root ?: ''); p.setProperty('instance', sel.instance ?: ''); p.setProperty('env', sel.env ?: '')
        p.setProperty('testcases', (sel.tcs ?: []).join(','))
        (sel.rows ?: [:]).each { tc, ids -> if (ids != null) p.setProperty("rows.${tc}".toString(), ids.join('|')) }
        lastFile().withOutputStream { p.store(it, 'TsRunner: last selection') }
    } catch (Throwable ignore) { }
}

// "1,3-5" or "*" -> list of testcase indexes that exist in the workbook
List<String> parseTestcaseList(String spec, Collection<String> available) {
    String s = (spec ?: '').trim()
    if (!s || s == '*' || s.equalsIgnoreCase('all')) return new ArrayList<String>(available)
    Set<String> out = new LinkedHashSet<String>()
    s.split('[,;]').each { part ->
        String p = part.trim()
        Matcher m = Pattern.compile('^(\\d+)\\s*-\\s*(\\d+)$').matcher(p)
        if (m.matches()) { for (int i = (m.group(1) as int); i <= (m.group(2) as int); i++) out << i.toString() }
        else if (p) out << normIdx(p)
    }
    return available.findAll { out.contains(it) } as List<String>
}

Map selectionFromProps(Map last) {
    String hint = P('ts.root', last.root ?: '')
    File root = findRoot(hint)
    if (root == null) throw new IllegalStateException("Cannot find the TsTesttool folder (the one with the Suites folder). Set -Jts.root=<folder>.")
    List<String> instances = listInstances(root)
    String instance = P('ts.instance', instances.size() == 1 ? instances[0] : '')
    if (!instance) throw new IllegalStateException("Set -Jts.instance=<name>. Instances: ${instances.join(', ')}")
    String env = P('ts.env', '')
    if (!env) throw new IllegalStateException("Set -Jts.env=<environment>. Environments: ${loadApp(root).envs*.name.join(', ')}")
    File dir = new File(suitesDir(root) ?: new File(root, 'Suites'), instance)
    File xlsx = dir.isDirectory() ? findWorkbook(dir) : null
    if (xlsx == null) throw new IllegalStateException("Instance '${instance}' has no workbook in ${dir}.")
    Map model = readModel(xlsx)
    List<String> tcs = parseTestcaseList(P('ts.testcases', '*'), model.testcases.keySet())
    String rowSpec = P('ts.rows', '*')
    Map rows = [:]
    if (rowSpec != '*' && !rowSpec.equalsIgnoreCase('all')) {
        List<String> ids = rowSpec.split('[,;]').collect { it.trim() }.findAll { it }
        tcs.each { rows[it] = ids }
    }
    return [root: root.path, instance: instance, env: env, tcs: tcs, rows: rows]
}

// ================================================================ config sheet editing and "open" buttons
// The config sheet as a grid of text: headers, rows (text per column) and, per row, its row number in the sheet (-1 = a new row).
Map readConfigGrid(File xlsx) {
    byte[] bytes = Files.readAllBytes(xlsx.toPath())
    def wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))
    try {
        DataFormatter fmt = new DataFormatter()
        def evaluator = wb.getCreationHelper().createFormulaEvaluator()
        def sh = null
        for (int i = 0; i < wb.numberOfSheets; i++) if (wb.getSheetName(i).equalsIgnoreCase('config')) sh = wb.getSheetAt(i)
        if (sh == null) throw new IllegalStateException("The workbook has no 'config' sheet.")
        int first = sh.getFirstRowNum()
        def hdr = sh.getRow(first)
        List<String> headers = []; List<Integer> cols = []
        if (hdr != null) for (int c = 0; c < hdr.getLastCellNum(); c++) {
            String t = cellText(hdr.getCell(c), fmt, evaluator).trim()
            if (t) { headers << t; cols << c }
        }
        List<List<String>> rows = []; List<Integer> idx = []
        for (int r = first + 1; r <= sh.getLastRowNum(); r++) {
            def row = sh.getRow(r)
            if (row == null) continue
            List<String> vals = cols.collect { c -> cellText(row.getCell(c), fmt, evaluator) }
            if (vals.any { !it.trim().isEmpty() }) { rows << vals; idx << r }
        }
        return [headers: headers, cols: cols, rows: rows, idx: idx]
    } finally { wb.close() }
}

void setCellText(def cell, String text) {
    String type = cell.getCellType().toString()
    String t = text ?: ''
    if (t.trim().isEmpty()) { cell.setBlank(); return }
    if (type == 'NUMERIC' && t.trim() ==~ /-?\d+(\.\d+)?/) { cell.setCellValue(Double.parseDouble(t.trim())); return }
    if (type == 'BOOLEAN' && (t.trim().equalsIgnoreCase('true') || t.trim().equalsIgnoreCase('false'))) { cell.setCellValue(t.trim().equalsIgnoreCase('true')); return }
    cell.setCellValue(t)
}

// Writes the grid back to the config sheet: only cells that changed are touched, new rows are added at the end, rows that
// are no longer listed are removed. A backup copy of the workbook is made first. Returns the backup file.
File saveConfigGrid(File xlsx, Map orig, List<List<String>> rows, List<Integer> idx) {
    byte[] bytes = Files.readAllBytes(xlsx.toPath())
    String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern('yyyyMMdd-HHmmss'))
    String base = xlsx.name.replaceAll('(?i)\\.xlsx$', '')
    File backup = new File(xlsx.parentFile, "${base}.backup.${stamp}.xlsx")
    def wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))
    File tmp = new File(xlsx.parentFile, "${base}.saving.tmp")
    try {
        DataFormatter fmt = new DataFormatter()
        def evaluator = wb.getCreationHelper().createFormulaEvaluator()
        def sh = null
        for (int i = 0; i < wb.numberOfSheets; i++) if (wb.getSheetName(i).equalsIgnoreCase('config')) sh = wb.getSheetAt(i)
        List<Integer> cols = orig.cols
        // changed cells of rows that stay
        rows.eachWithIndex { List<String> vals, int i ->
            int r = idx[i]
            if (r < 0) return
            def row = sh.getRow(r) ?: sh.createRow(r)
            cols.eachWithIndex { int c, int k ->
                def cell = row.getCell(c)
                String now = vals[k] ?: ''
                String was = cellText(cell, fmt, evaluator)
                if (now != was) { if (cell == null) cell = row.createCell(c); setCellText(cell, now) }
            }
        }
        // removed rows (from the bottom up, so the numbers stay right)
        List<Integer> kept = idx.findAll { it >= 0 }
        List<Integer> removed = (orig.idx as List<Integer>).findAll { !kept.contains(it) }.sort().reverse()
        removed.each { int r ->
            def row = sh.getRow(r)
            if (row != null) sh.removeRow(row)
            if (r < sh.getLastRowNum()) sh.shiftRows(r + 1, sh.getLastRowNum(), -1)
        }
        // new rows at the end
        rows.eachWithIndex { List<String> vals, int i ->
            if (idx[i] >= 0) return
            int r = sh.getLastRowNum() + 1
            def row = sh.createRow(r)
            def prev = r > 0 ? sh.getRow(r - 1) : null
            cols.eachWithIndex { int c, int k ->
                String t = vals[k] ?: ''
                def cell = row.createCell(c)
                if (prev?.getCell(c) != null) cell.setCellStyle(prev.getCell(c).getCellStyle())
                if (!t.trim().isEmpty()) cell.setCellValue(t)
            }
        }
        tmp.withOutputStream { wb.write(it) }
    } finally { wb.close() }
    Files.copy(xlsx.toPath(), backup.toPath())
    try { Files.move(tmp.toPath(), xlsx.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
    catch (Throwable t) {
        tmp.delete(); backup.delete()
        throw new IllegalStateException("Cannot write ${xlsx.name} (is it open in Excel? close it and try again): ${t.message}")
    }
    return backup
}

File newestFile(List<File> files) {
    return files.findAll { it != null && it.isFile() }.max { it.lastModified() }
}

// Opens a file or folder with the program Windows (or the desktop) has for it. Returns an error text, or '' when it worked.
String openOnDesktop(File f) {
    if (f == null || !f.exists()) return "Nothing to open yet: ${f}"
    try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) { Desktop.getDesktop().open(f); return '' }
    } catch (Throwable ignore) { }
    try {
        if (System.getProperty('os.name', '').toLowerCase().contains('win')) {
            new ProcessBuilder('cmd', '/c', 'start', '""', f.path).start()
            return ''
        }
    } catch (Throwable t) { return "Could not open ${f}: ${t.message}" }
    return "Could not open ${f}: no program is set for it."
}

Map chooseSelection() {
    Map last = readLast()
    if (!guiAvailable()) {
        log.info('TsRunner: no GUI, taking the selection from the -Jts.* properties')
        return selectionFromProps(last)
    }
    return showSelectionDialog(last)
}

Map showSelectionDialog(Map last) {
    Map out = [sel: null]
    Runnable ui = { out.sel = buildAndShowDialog(last) } as Runnable
    if (SwingUtilities.isEventDispatchThread()) ui.run() else SwingUtilities.invokeAndWait(ui)
    return out.sel
}

String htmlEscape(String s) { return (s ?: '').replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;') }

Map buildAndShowDialog(Map last) {
    Map out = [sel: null]
    JDialog dlg = new JDialog((Frame) null, 'TsRunner - choose what to run', true)
    dlg.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE)
    File startRoot = findRoot(P('ts.root', last.root ?: ''))
    JTextField rootField = new JTextField(startRoot ? startRoot.path : (last.root ?: ''), 42)
    JButton browse = new JButton('Browse...')
    JComboBox envCombo = new JComboBox()
    JComboBox instCombo = new JComboBox()
    JPanel tcPanel = new JPanel(); tcPanel.setLayout(new BoxLayout(tcPanel, BoxLayout.Y_AXIS))
    JPanel rowPanel = new JPanel(); rowPanel.setLayout(new BoxLayout(rowPanel, BoxLayout.Y_AXIS))
    JLabel status = new JLabel(' ')
    JButton validateBtn = new JButton('Validate'), runBtn = new JButton('Run'), cancelBtn = new JButton('Cancel')
    JButton tcAll = new JButton('All'), tcNone = new JButton('None'), rowAll = new JButton('All'), rowNone = new JButton('None')
    validateBtn.setName('validate'); runBtn.setName('run'); cancelBtn.setName('cancel')

    Map model = null
    Map app = null
    Map<String, JCheckBox> tcBoxes = [:]
    Map<String, Map<String, JCheckBox>> rowBoxes = [:]
    boolean busy = false

    Closure showStatus = { List<String> errors, List<String> warnings, String okText ->
        StringBuilder sb = new StringBuilder('<html>')
        errors.take(6).each { sb.append('<font color="#b00020">ERROR: ').append(htmlEscape(it)).append('</font><br>') }
        if (errors.size() > 6) sb.append("<font color=\"#b00020\">... and ${errors.size() - 6} more errors</font><br>")
        warnings.take(4).each { sb.append('<font color="#8a5a00">warning: ').append(htmlEscape(it)).append('</font><br>') }
        if (warnings.size() > 4) sb.append("<font color=\"#8a5a00\">... and ${warnings.size() - 4} more warnings</font><br>")
        if (!errors) sb.append(htmlEscape(okText))
        status.setText(sb.append('</html>').toString())
    }

    Closure rebuildLists = {
        tcPanel.removeAll(); rowPanel.removeAll(); tcBoxes.clear(); rowBoxes.clear()
        if (model != null) {
            model.testcases.each { tc, e ->
                boolean tcOn = last.tcs == null ? true : last.tcs.contains(tc)
                JCheckBox box = new JCheckBox("${tc}   ${e.name}".toString(), tcOn)
                tcBoxes[tc] = box
                tcPanel.add(box)
                JPanel group = new JPanel(); group.setLayout(new BoxLayout(group, BoxLayout.Y_AXIS))
                group.setBorder(new TitledBorder("Testcase ${tc}: ${e.name}".toString()))
                Map<String, JCheckBox> boxes = new LinkedHashMap()
                List ticked = last.rows ? last.rows[tc] : null
                model.requestRows.findAll { it.tc == tc }.each { r ->
                    JCheckBox rb = new JCheckBox("${r.dataId}   (row ${r.num})".toString(), ticked == null || ticked.contains(r.dataId))
                    rb.setEnabled(tcOn)
                    boxes[r.dataId] = rb
                    group.add(rb)
                }
                rowBoxes[tc] = boxes
                rowPanel.add(group)
                box.addActionListener({ e2 -> boxes.values().each { it.setEnabled(box.isSelected()) } } as ActionListener)
            }
        }
        tcPanel.revalidate(); tcPanel.repaint(); rowPanel.revalidate(); rowPanel.repaint()
    }

    // ---- Config tab: the config sheet of the chosen suite as an editable table
    Closure reloadModel = null
    DefaultTableModel cfgModel = new DefaultTableModel()
    Map cfgOrig = [headers: [], cols: [], rows: [], idx: []]
    List<Integer> cfgIdx = []
    String cfgSuite = null
    JTable cfgTable = new JTable(cfgModel)
    cfgTable.setName('configTable')
    cfgTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF)
    cfgTable.setRowHeight(22)
    cfgTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
    cfgTable.putClientProperty('terminateEditOnFocusLost', Boolean.TRUE)
    JLabel cfgNote = new JLabel(' ')
    JButton cfgSave = new JButton('Save to workbook'), cfgRevert = new JButton('Revert'), cfgAdd = new JButton('Add step'), cfgDelete = new JButton('Delete step')
    cfgSave.setName('cfgSave'); cfgRevert.setName('cfgRevert'); cfgAdd.setName('cfgAdd'); cfgDelete.setName('cfgDelete')
    Color changedBg = new Color(0xFF, 0xF3, 0xB0)

    Closure cfgCellChanged = { int r, int c ->
        int sheetRow = r < cfgIdx.size() ? cfgIdx[r] : -1
        if (sheetRow < 0) return true
        int o = (cfgOrig.idx as List).indexOf(sheetRow)
        if (o < 0) return true
        String was = (cfgOrig.rows[o][c] ?: '').toString()
        String now = (cfgModel.getValueAt(r, c) ?: '').toString()
        return was != now
    }
    Closure cfgDirty = {
        if (cfgModel.getRowCount() != (cfgOrig.rows as List).size()) return true
        for (int r = 0; r < cfgModel.getRowCount(); r++) for (int c = 0; c < cfgModel.getColumnCount(); c++) if (cfgCellChanged(r, c)) return true
        return false
    }
    Closure cfgRefreshNote = {
        boolean d = cfgDirty()
        cfgNote.setText(d ? 'Unsaved changes (yellow cells)' : (cfgOrig.headers ? 'No changes' : ' '))
        cfgNote.setForeground(d ? new Color(0x7A, 0x4B, 0x00) : Color.DARK_GRAY)
        cfgSave.setEnabled(d); cfgRevert.setEnabled(d)
        cfgTable.repaint()
    }
    cfgTable.setDefaultRenderer(Object, new DefaultTableCellRenderer() {
        Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int r, int c) {
            Component comp = super.getTableCellRendererComponent(t, v, sel, foc, r, c)
            if (!sel) comp.setBackground(cfgCellChanged(r, c) ? changedBg : Color.WHITE)
            return comp
        }
    })
    cfgModel.addTableModelListener({ e -> cfgRefreshNote() } as javax.swing.event.TableModelListener)

    Closure loadConfig = {
        String inst = instCombo.getSelectedItem()?.toString()
        File root = new File(rootField.getText().trim())
        cfgModel.setRowCount(0); cfgModel.setColumnCount(0); cfgIdx.clear()
        cfgOrig = [headers: [], cols: [], rows: [], idx: []]
        cfgSuite = inst
        if (inst) {
            try {
                File dir = new File(suitesDir(root) ?: new File(root, 'Suites'), inst)
                cfgOrig = readConfigGrid(findWorkbook(dir))
                cfgModel.setColumnIdentifiers(cfgOrig.headers as Object[])
                cfgOrig.rows.each { cfgModel.addRow(it as Object[]) }
                cfgIdx.addAll(cfgOrig.idx as List<Integer>)
                cfgOrig.headers.eachWithIndex { String h, int c ->
                    String hl = h.toLowerCase()
                    int w = hl == 'targeturl' ? 340 : hl == 'stepconfig' ? 260 : hl == 'templetsource' ? 170 : hl == 'stepname' ? 150 : hl == 'testcase' ? 150 : hl.startsWith('header_') ? 140 : 90
                    cfgTable.getColumnModel().getColumn(c).setPreferredWidth(w)
                }
            } catch (Throwable t) { showStatus(["Cannot read the config sheet: ${t.message}".toString()], [], '') }
        }
        cfgRefreshNote()
    }

    Closure cfgStopEdit = { if (cfgTable.isEditing()) cfgTable.getCellEditor().stopCellEditing() }
    // returns true when the changes are saved (or there is nothing to save)
    Closure cfgSaveNow = {
        cfgStopEdit()
        if (!cfgDirty()) return true
        String inst = cfgSuite
        File root = new File(rootField.getText().trim())
        try {
            File xlsx = findWorkbook(new File(suitesDir(root) ?: new File(root, 'Suites'), inst))
            List<List<String>> rows = []
            for (int r = 0; r < cfgModel.getRowCount(); r++) rows << (0..<cfgModel.getColumnCount()).collect { c -> (cfgModel.getValueAt(r, c) ?: '').toString() }
            File backup = saveConfigGrid(xlsx, cfgOrig, rows, new ArrayList<Integer>(cfgIdx))
            loadConfig()
            reloadModel()
            showStatus([], [], "Saved ${xlsx.name}. Backup: ${backup.name}".toString())
            return true
        } catch (Throwable t) { showStatus([t.message ?: t.toString()], [], ''); return false }
    }
    cfgSave.addActionListener({ e -> cfgSaveNow() } as ActionListener)
    cfgRevert.addActionListener({ e -> cfgStopEdit(); loadConfig() } as ActionListener)
    cfgAdd.addActionListener({ e ->
        cfgStopEdit()
        if (!cfgOrig.headers) return
        Object[] blank = new Object[cfgOrig.headers.size()]
        int at = cfgOrig.headers.findIndexOf { it.equalsIgnoreCase('steptype') }
        blank.eachWithIndex { o, i -> blank[i] = '' }
        if (at >= 0) blank[at] = 'HTTP'
        cfgModel.addRow(blank); cfgIdx << -1
        int lastRow = cfgModel.getRowCount() - 1
        cfgTable.getSelectionModel().setSelectionInterval(lastRow, lastRow)
        cfgTable.scrollRectToVisible(cfgTable.getCellRect(lastRow, 0, true))
    } as ActionListener)
    cfgDelete.addActionListener({ e ->
        cfgStopEdit()
        int[] sel = cfgTable.getSelectedRows()
        if (!sel) return
        if (JOptionPane.showConfirmDialog(dlg, "Delete ${sel.length} step row(s) from the config sheet? (Applied when you save.)".toString(), 'Delete step', JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        sel.toList().sort().reverse().each { int r -> cfgModel.removeRow(r); cfgIdx.remove(r) }
    } as ActionListener)

    reloadModel = {
        model = null
        String inst = instCombo.getSelectedItem()?.toString()
        File root = new File(rootField.getText().trim())
        if (inst) {
            try {
                File dir = new File(suitesDir(root) ?: new File(root, 'Suites'), inst)
                model = readModel(findWorkbook(dir))
                Map v = validateModel(model, dir, root)
                showStatus(v.errors, v.warnings, "Workbook loaded: ${model.testcases.size()} testcases, ${model.requestRows.size()} data rows.")
            } catch (Throwable t) { showStatus(["Cannot read the workbook: ${t.message}".toString()], [], '') }
        }
        rebuildLists()
        loadConfig()
    }

    Closure reloadRoot = {
        busy = true
        File root = new File(rootField.getText().trim())
        envCombo.removeAllItems(); instCombo.removeAllItems()
        if (suitesDir(root) != null) {
            app = loadApp(root)
            app.envs.each { envCombo.addItem(it.name) }
            listInstances(root).each { instCombo.addItem(it) }
            if (last.env) envCombo.setSelectedItem(last.env)
            if (last.instance) instCombo.setSelectedItem(last.instance)
            if (app.warning) showStatus([], [app.warning], '')
        } else {
            app = null
            showStatus(["No Suites folder in ${root}. Browse to the TsTesttool folder.".toString()], [], '')
        }
        busy = false
        reloadModel()
    }

    Closure collect = {
        List<String> tcs = tcBoxes.findAll { k, b -> b.isSelected() }.keySet() as List
        Map rows = [:]
        tcs.each { tc ->
            Map<String, JCheckBox> boxes = rowBoxes[tc]
            List ticked = boxes.findAll { id, b -> b.isSelected() }.keySet() as List
            rows[tc] = (ticked.size() == boxes.size()) ? null : ticked
        }
        return [root: rootField.getText().trim(), instance: instCombo.getSelectedItem()?.toString(), env: envCombo.getSelectedItem()?.toString(), tcs: tcs, rows: rows]
    }

    Closure check = {
        Map sel = collect()
        List<String> errors = [], warnings = []
        if (model == null) errors << 'No workbook is loaded.'
        else {
            File root = new File(sel.root)
            Map v = validateModel(model, new File(suitesDir(root) ?: new File(root, 'Suites'), sel.instance), root)
            errors.addAll(v.errors); warnings.addAll(v.warnings)
            if (!sel.env) errors << 'Choose an environment.'
            if (!sel.tcs) errors << 'Tick at least one testcase.'
            else if (sel.tcs.every { tc -> rowBoxes[tc].values().every { !it.isSelected() } }) errors << 'Tick at least one row.'
        }
        showStatus(errors, warnings, 'Everything checks out.')
        return [sel: sel, errors: errors]
    }

    browse.addActionListener({ e ->
        JFileChooser fc = new JFileChooser(rootField.getText().trim())
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY)
        if (fc.showOpenDialog(dlg) == JFileChooser.APPROVE_OPTION) { rootField.setText(fc.getSelectedFile().path); reloadRoot() }
    } as ActionListener)
    rootField.addActionListener({ e -> reloadRoot() } as ActionListener)
    instCombo.addActionListener({ e ->
        if (busy) return
        if (cfgSuite != null && cfgSuite != instCombo.getSelectedItem()?.toString() && cfgDirty()) {
            int a = JOptionPane.showConfirmDialog(dlg, "The config of '${cfgSuite}' has unsaved changes. Discard them?".toString(), 'Unsaved changes', JOptionPane.YES_NO_OPTION)
            if (a != JOptionPane.YES_OPTION) { busy = true; instCombo.setSelectedItem(cfgSuite); busy = false; return }
        }
        reloadModel()
    } as ActionListener)
    tcAll.addActionListener({ e -> tcBoxes.values().each { it.setSelected(true) }; rowBoxes.values().each { m -> m.values().each { it.setEnabled(true) } } } as ActionListener)
    tcNone.addActionListener({ e -> tcBoxes.values().each { it.setSelected(false) }; rowBoxes.values().each { m -> m.values().each { it.setEnabled(false) } } } as ActionListener)
    rowAll.addActionListener({ e -> rowBoxes.values().each { m -> m.values().each { it.setSelected(true) } } } as ActionListener)
    rowNone.addActionListener({ e -> rowBoxes.values().each { m -> m.values().each { it.setSelected(false) } } } as ActionListener)
    validateBtn.addActionListener({ e -> check() } as ActionListener)
    runBtn.addActionListener({ e ->
        cfgStopEdit()
        if (cfgDirty()) {
            int a = JOptionPane.showConfirmDialog(dlg, 'The config has unsaved changes. Save them to the workbook before running?', 'Unsaved changes', JOptionPane.YES_NO_CANCEL_OPTION)
            if (a == JOptionPane.CANCEL_OPTION || a == JOptionPane.CLOSED_OPTION) return
            if (a == JOptionPane.YES_OPTION && !cfgSaveNow()) return
        }
        Map r = check()
        if (r.errors) return
        saveLast(r.sel)
        out.sel = r.sel
        dlg.dispose()
    } as ActionListener)
    cancelBtn.addActionListener({ e -> dlg.dispose() } as ActionListener)

    JPanel top = new JPanel(new GridLayout(3, 1, 4, 4))
    JPanel l1 = new JPanel(new FlowLayout(FlowLayout.LEFT)); l1.add(new JLabel('Folder:')); l1.add(rootField); l1.add(browse)
    JPanel l2 = new JPanel(new FlowLayout(FlowLayout.LEFT)); l2.add(new JLabel('Environment:')); l2.add(envCombo)
    JPanel l3 = new JPanel(new FlowLayout(FlowLayout.LEFT)); l3.add(new JLabel('Suite:')); l3.add(instCombo)
    top.add(l1); top.add(l2); top.add(l3)

    JPanel left = new JPanel(new BorderLayout())
    JPanel leftHead = new JPanel(new FlowLayout(FlowLayout.LEFT)); leftHead.add(new JLabel('Testcases')); leftHead.add(tcAll); leftHead.add(tcNone)
    left.add(leftHead, BorderLayout.NORTH); left.add(new JScrollPane(tcPanel), BorderLayout.CENTER)
    JPanel right = new JPanel(new BorderLayout())
    JPanel rightHead = new JPanel(new FlowLayout(FlowLayout.LEFT)); rightHead.add(new JLabel('Rows')); rightHead.add(rowAll); rightHead.add(rowNone)
    right.add(rightHead, BorderLayout.NORTH); right.add(new JScrollPane(rowPanel), BorderLayout.CENTER)
    JPanel middle = new JPanel(new GridLayout(1, 2, 8, 8)); middle.add(left); middle.add(right)

    JPanel cfgTop = new JPanel(new FlowLayout(FlowLayout.LEFT))
    cfgTop.add(cfgSave); cfgTop.add(cfgRevert); cfgTop.add(cfgAdd); cfgTop.add(cfgDelete); cfgTop.add(cfgNote)
    JPanel cfgPanel = new JPanel(new BorderLayout())
    cfgPanel.add(cfgTop, BorderLayout.NORTH)
    cfgPanel.add(new JScrollPane(cfgTable, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED), BorderLayout.CENTER)
    cfgPanel.add(new JLabel('<html>Double-click a cell to edit. Yellow cells have unsaved changes. Close the workbook in Excel before saving; a backup copy is made on every save.</html>'), BorderLayout.SOUTH)

    JTabbedPane tabs = new JTabbedPane()
    tabs.setName('tabs')
    tabs.addTab('Run', middle)
    tabs.addTab('Config', cfgPanel)

    // "Open" buttons: the files of the chosen suite
    Closure suiteDir = {
        File root = new File(rootField.getText().trim())
        String inst = instCombo.getSelectedItem()?.toString()
        return inst ? new File(suitesDir(root) ?: new File(root, 'Suites'), inst) : null
    }
    Closure openThing = { String what ->
        File dir = suiteDir()
        if (dir == null) { showStatus(['Choose a suite first.'], [], ''); return }
        String env = envCombo.getSelectedItem()?.toString() ?: ''
        File target = null
        switch (what) {
            case 'workbook': target = findWorkbook(dir); break
            case 'history':
                List<File> hist = []
                ['failed', 'passed'].each { k -> File d = new File(dir, "History/${env}/${k}"); if (d.isDirectory()) hist.addAll(d.listFiles().findAll { it.name.toLowerCase().endsWith('.xlsx') }) }
                target = newestFile(hist); break
            case 'log': target = newestFile((new File(dir, 'Logs').listFiles() ?: [] as File[]).findAll { it.name.toLowerCase().endsWith('.log') }.toList()); break
            case 'summary': target = newestFile((new File(dir, 'Results').listFiles() ?: [] as File[]).findAll { it.name.toLowerCase().endsWith('-summary.txt') }.toList()); break
            case 'historyDir': target = new File(dir, "History/${env}"); if (!target.isDirectory()) target = new File(dir, 'History'); break
            case 'suiteDir': target = dir; break
        }
        if (target == null) { showStatus([], ["Nothing to open yet for '${what}' (no run has produced it)." .toString()], ''); return }
        String err = openOnDesktop(target)
        if (err) showStatus([err], [], '') else showStatus([], [], "Opened ${target}".toString())
    }
    JPanel openBar = new JPanel(new FlowLayout(FlowLayout.LEFT))
    openBar.setBorder(new TitledBorder('Open'))
    [['Workbook (Excel)', 'workbook'], ['Latest history file', 'history'], ['Log', 'log'], ['Summary', 'summary'], ['History folder', 'historyDir'], ['Suite folder', 'suiteDir']].each { pair ->
        JButton b = new JButton(pair[0]); b.setName('open_' + pair[1])
        b.addActionListener({ e -> cfgStopEdit(); openThing(pair[1]) } as ActionListener)
        openBar.add(b)
    }

    JPanel bottom = new JPanel(new BorderLayout())
    status.setPreferredSize(new Dimension(960, 80)); status.setVerticalAlignment(JLabel.TOP)
    JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT)); buttons.add(validateBtn); buttons.add(runBtn); buttons.add(cancelBtn)
    JPanel lower = new JPanel(new BorderLayout()); lower.add(openBar, BorderLayout.NORTH); lower.add(status, BorderLayout.CENTER)
    bottom.add(lower, BorderLayout.CENTER); bottom.add(buttons, BorderLayout.SOUTH)

    dlg.getContentPane().setLayout(new BorderLayout(8, 8))
    dlg.getContentPane().add(top, BorderLayout.NORTH)
    dlg.getContentPane().add(tabs, BorderLayout.CENTER)
    dlg.getContentPane().add(bottom, BorderLayout.SOUTH)
    dlg.setSize(1040, 760)
    dlg.setLocationRelativeTo(null)
    dlg.setAlwaysOnTop(true)
    reloadRoot()
    dlg.setVisible(true)      // modal: returns when the dialog is closed
    return out.sel
}

// ================================================================ queue and state
Map buildQueue(Map model, Map sel) {
    List<Map> queue = []
    List<String> unknownRows = []
    model.testcases.each { tc, e ->
        if (!sel.tcs.contains(tc)) return
        List wanted = sel.rows ? sel.rows[tc] : null
        List<Map> rows = model.requestRows.findAll { it.tc == tc }
        if (wanted != null) {
            wanted.each { id -> if (!rows.any { it.dataId.equalsIgnoreCase(id) }) unknownRows << "testcase ${tc}: row '${id}'" }
            rows = rows.findAll { r -> wanted.any { it.equalsIgnoreCase(r.dataId) } }
        }
        rows.each { r ->
            queue << [tc: tc, tcName: e.name, dataId: r.dataId, reqRow: r, respRow: model.responseRows["${tc}|${r.dataId.toLowerCase()}".toString()],
                      steps: e.steps.findAll { it.enabled }, stepIdx: 0, began: false, finished: false, stopped: false, run: null, results: [],
                      stats: [passed: 0, failed: 0, bugs: 0, skipped: 0]]
        }
    }
    return [queue: queue, unknownRows: unknownRows]
}

void beginTask(Map st, Map task) {
    task.began = true
    Map v = new TreeMap(String.CASE_INSENSITIVE_ORDER)
    st.envVars.each { k, val -> v[k] = val }
    v['env'] = st.env
    v['environment'] = st.env                  // Runtime.Get("environment") in a script, _environment_ in a template
    task.skippedSteps = 0
    task.run = [vars: v, responses: new TreeMap(String.CASE_INSENSITIVE_ORDER), client: null, cells: new TreeMap(String.CASE_INSENSITIVE_ORDER),
                resolving: new HashSet<String>(), scoped: new ArrayList<String>(), errors: new TreeMap(String.CASE_INSENSITIVE_ORDER), curStep: '']
    task.checks = parseChecks(st, task)
}

@Field final Set<String> ROW_META = ['testcaseindex', 'testcase', 'dataid', 'dontrun'] as Set

// The columns of the request row as variables for ONE step, the way the original tool does it:
//   "createcase.serie" is _serie_ in the step createcase (and only there); a column without a prefix (Keyflow, corrilationid, Description) is visible in every step.
void scopeVars(Map st, Map task, Map step) {
    Map vars = task.run.vars
    task.run.scoped.each { vars.remove(it) }
    task.run.scoped.clear()
    st.envVars.each { k, val -> if (!vars.containsKey(k)) vars[k] = val }
    task.run.curStep = step.name
    task.run.errors.clear()
    Map<String, String> pick = new TreeMap(String.CASE_INSENSITIVE_ORDER)        // variable name -> column header
    task.reqRow.v.keySet().each { String h -> if (!ROW_META.contains(h.toLowerCase()) && h.indexOf('.') < 0) pick[h] = h }
    String prefix = step.name.toLowerCase() + '.'
    task.reqRow.v.keySet().each { String h -> if (h.toLowerCase().startsWith(prefix) && h.length() > prefix.length()) pick[h.substring(prefix.length())] = h }
    pick.each { String name, String h ->
        try { vars[name] = cellValue(st, task, h) } catch (Throwable t) { vars[name] = ''; task.run.errors[name] = t.message }
        task.run.scoped << name
    }
}

// The value of one request cell with <guid>, <randomnumber_8>, <datum:..>, <From_response_..> and so on filled in. Done once per row, so that a cell
// referred to later (<From_request_MM.filnamn_r>) is exactly what was sent.
String cellValue(Map st, Map task, String header) {
    Map cells = task.run.cells
    if (cells.containsKey(header)) return cells[header]
    String raw = (task.reqRow.v[header] ?: '').trim()
    if (!task.run.resolving.add(header)) throw new IllegalStateException("The request cell '${header}' refers to itself.")
    try {
        String val = raw.isEmpty() ? '' : resolveText(st, task, raw)
        cells[header] = val
        return val
    } finally { task.run.resolving.remove(header) }
}

// a request column of this row, in the form of its header ("MM.filnamn") or, in the current step, of its short name ("filnamn")
String requestHeader(Map task, String ref) {
    if (task.reqRow.v.containsKey(ref)) return ref
    String own = task.run.curStep + '.' + ref
    return task.reqRow.v.containsKey(own) ? own : null
}

String randomDigits(int n) {
    Random rnd = new Random()
    StringBuilder sb = new StringBuilder().append(1 + rnd.nextInt(9))
    for (int i = 1; i < n; i++) sb.append(rnd.nextInt(10))
    return sb.toString()
}

// .NET custom date format, as the original tool does it (mm is MINUTES, MM is the month: "yyyymmdd" gives year + minutes + day, like in the original)
String dotnetDate(String fmt) {
    java.time.LocalDateTime t = java.time.LocalDateTime.now()
    StringBuilder sb = new StringBuilder()
    int i = 0
    while (i < fmt.length()) {
        char c = fmt.charAt(i)
        int j = i
        while (j < fmt.length() && fmt.charAt(j) == c) j++
        int n = j - i
        switch (c) {
            case 'y' as char: sb.append(n >= 3 ? String.format('%04d', t.year) : String.format('%02d', t.year % 100)); break
            case 'M' as char:
                if (n == 1) sb.append(t.monthValue) else if (n == 2) sb.append(String.format('%02d', t.monthValue))
                else sb.append(t.month.getDisplayName(n == 3 ? java.time.format.TextStyle.SHORT : java.time.format.TextStyle.FULL, Locale.getDefault()))
                break
            case 'd' as char:
                if (n == 1) sb.append(t.dayOfMonth) else if (n == 2) sb.append(String.format('%02d', t.dayOfMonth))
                else sb.append(t.dayOfWeek.getDisplayName(n == 3 ? java.time.format.TextStyle.SHORT : java.time.format.TextStyle.FULL, Locale.getDefault()))
                break
            case 'H' as char: sb.append(n == 1 ? t.hour.toString() : String.format('%02d', t.hour)); break
            case 'h' as char: int h12 = t.hour % 12 == 0 ? 12 : t.hour % 12; sb.append(n == 1 ? h12.toString() : String.format('%02d', h12)); break
            case 'm' as char: sb.append(n == 1 ? t.minute.toString() : String.format('%02d', t.minute)); break
            case 's' as char: sb.append(n == 1 ? t.second.toString() : String.format('%02d', t.second)); break
            case 'f' as char: sb.append(String.format('%09d', t.nano).substring(0, Math.min(n, 9))); break
            case 't' as char: String ap = t.hour < 12 ? 'AM' : 'PM'; sb.append(n == 1 ? ap.substring(0, 1) : ap); break
            default: for (int k = 0; k < n; k++) sb.append(c)
        }
        i = j
    }
    return sb.toString()
}

// ignoreempty: members that are empty after the placeholders were filled in (""/null/{}) are left out of the JSON; [] stays
def pruneEmpty(def node) {
    if (node instanceof Map) {
        Map out = new LinkedHashMap()
        node.each { k, v -> def pv = pruneEmpty(v); if (!emptyJson(pv)) out[k] = pv }
        return out
    }
    if (node instanceof List) return node.collect { pruneEmpty(it) }.findAll { !emptyJson(it) }
    return node
}
// JSON with 2-space indentation, non-ASCII characters left as they are (JsonOutput.prettyPrint would turn them into \\u00f6)
String prettyJson(def node, int level) {
    String pad = '  ' * (level + 1), end = '  ' * level
    if (node instanceof Map) {
        if (node.isEmpty()) return '{}'
        return '{\n' + node.collect { k, v -> pad + jsonText(k.toString()) + ': ' + prettyJson(v, level + 1) }.join(',\n') + '\n' + end + '}'
    }
    if (node instanceof List) {
        if (node.isEmpty()) return '[]'
        return '[\n' + node.collect { pad + prettyJson(it, level + 1) }.join(',\n') + '\n' + end + ']'
    }
    return jsonText(node)
}
String jsonText(def v) { return new groovy.json.JsonGenerator.Options().disableUnicodeEscaping().build().toJson(v) }

// "forms": [ { "fields": [ {name, value}, ... ] } ]  ->  "forms": { name: "value", ... }   (values become text, null stays null; other members of a form are kept)
def flattenFormsNode(def v) {
    if (v instanceof Map) {
        Map out = new LinkedHashMap()
        v.each { k, val ->
            if (k.toString().equalsIgnoreCase('forms') && val instanceof List) {
                Map flat = new LinkedHashMap()
                boolean found = false
                val.each { form ->
                    if (!(form instanceof Map) || !(form['fields'] instanceof List)) return
                    found = true
                    form['fields'].each { f ->
                        if (!(f instanceof Map) || f['name'] == null) return
                        String n = f['name'].toString()
                        if (n.trim()) flat[n] = f['value'] == null ? null : f['value'].toString()
                    }
                    form.each { fk, fv -> if (!fk.toString().equalsIgnoreCase('fields')) flat[fk] = flattenFormsNode(fv) }
                }
                out[k] = found ? flat : flattenFormsNode(val)
            } else out[k] = flattenFormsNode(val)
        }
        return out
    }
    if (v instanceof List) return v.collect { flattenFormsNode(it) }
    return v
}

boolean emptyJson(def v) { return v == null || (v instanceof CharSequence && v.toString().isEmpty()) || (v instanceof Map && v.isEmpty()) }

// true while there is a step left to run; closes finished rows (history file) on the way
boolean advance(Map st) {
    while (st.taskIdx < st.queue.size()) {
        Map t = st.queue[st.taskIdx]
        if (!t.began) beginTask(st, t)
        if (t.stepIdx < t.steps.size() && !t.stopped) return true
        finishTask(st, t)
        st.taskIdx++
    }
    return false
}

String histCell(Map task, String header) { return task.run.cells.containsKey(header) ? task.run.cells[header] : (task.reqRow.v[header] ?: '') }

void finishTask(Map st, Map task) {
    if (task.finished) return
    task.finished = true
    task.stats.skipped = task.skippedSteps + Math.max(0, task.steps.size() - task.stepIdx)
    st.totals.rows++
    st.totals.steps += task.stepIdx - task.skippedSteps
    ['passed', 'failed', 'bugs', 'skipped'].each { st.totals[it] += task.stats[it] }
    if (task.stats.failed > 0) st.totals.failedRows++
    if (task.results) {
        try { writeHistory(st, task) } catch (Throwable t) { note(st, 'ERROR', "History file for testcase ${task.tc} / ${task.dataId} could not be written: ${t.message}") }
    }
}

// ================================================================ templates and placeholders
String loadTemplateText(Map st, Map step) {
    String src = step.template
    if (!src) return step.cfg ? (jget(step.cfg, 'inline')?.toString() ?: '') : ''
    File f = resolveFile(st.instanceDir, st.root, src)
    if (f == null) throw new IllegalStateException("Template '${src}' was not found (looked in the instance folder, its Templates folder and the root).")
    String text = f.getText('UTF-8')
    return text.startsWith('﻿') ? text.substring(1) : text
}

// Content type: a short word from the workbook (json, xml, text, form ...) becomes a real media type
String contentTypeFor(String c) {
    String t = (c ?: '').trim()
    if (!t) return ''
    Map known = [json: 'application/json', xml: 'application/xml', text: 'text/plain', txt: 'text/plain', html: 'text/html',
                 form: 'application/x-www-form-urlencoded', urlencoded: 'application/x-www-form-urlencoded', 'form-urlencoded': 'application/x-www-form-urlencoded',
                 csv: 'text/csv', graphql: 'application/json', soap: 'text/xml']
    String k = t.toLowerCase()
    return known.containsKey(k) ? known[k] : t
}

String varText(Map task, String name) {
    if (task.run.errors.containsKey(name)) throw new IllegalStateException("Variable '${name}': ${task.run.errors[name]}")
    return (task.run.vars[name] ?: '').toString()
}

String resolveText(Map st, Map task, String text) {
    if (text == null || text.isEmpty()) return ''
    Map vars = task.run.vars
    List<String> names = vars.keySet().collect { it.toString() }.findAll { !it.isEmpty() }.sort { -it.length() }
    String alt = names.collect { Pattern.quote(it) }.join('|')
    // {env} / {environment} and {<setting of the environment in appsettings.json>}, e.g. https://api-{env}.example.com/...
    List<String> curly = (['env', 'environment'] + st.envVars.keySet().collect { it.toString() }).findAll { !it.isEmpty() }.unique().sort { -it.length() }
    String curlyAlt = curly.collect { Pattern.quote(it) }.join('|')
    // groups: 1,2 = <From_..>   3 = <runscript(..)>   4 = _*column*_   5 = {env}   6 = _column_
    // groups 7-11: <guid>, <randomnumber> / <randomnumber_8>, <datum> / <datum:yyyy-MM-dd>
    String rx = '<From_(response|request)_([^<>]+)>|<runscript\\((.*?)\\)>|_\\*([^*<>]+?)\\*_|\\{(' + curlyAlt + ')\\}' + "|_(${alt ?: '(?!)'})_" +
                '|<(guid)>|<(randomnumber)(?:_(\\d+))?>|<(datum)(?::([^<>]*))?>'
    Matcher m = Pattern.compile(rx, Pattern.CASE_INSENSITIVE | Pattern.DOTALL | Pattern.UNICODE_CASE).matcher(text)
    StringBuffer sb = new StringBuffer()
    while (m.find()) {
        String rep
        if (m.group(1) != null) rep = fromToken(st, task, m.group(1).toLowerCase(), m.group(2))
        else if (m.group(3) != null) rep = runScriptTag(st, task, m.group(3))
        else if (m.group(4) != null) rep = varText(task, m.group(4).trim())
        else if (m.group(5) != null) rep = envSetting(st, m.group(5))
        else if (m.group(6) != null) rep = varText(task, m.group(6))
        else if (m.group(7) != null) rep = UUID.randomUUID().toString()
        else if (m.group(8) != null) rep = randomDigits(m.group(9) ? (m.group(9) as int) : 6)
        else rep = dotnetDate(m.group(11) ?: 'yyyy-MM-dd')
        m.appendReplacement(sb, Matcher.quoteReplacement(rep ?: ''))
    }
    m.appendTail(sb)
    return sb.toString()
}

String envSetting(Map st, String name) {
    if (name.equalsIgnoreCase('env') || name.equalsIgnoreCase('environment')) return st.env
    return (st.envVars[name] ?: '').toString()
}

// "_*column*_" alone in a JSON string of GraphQL/CaseQL variables gives the typed value (numbers stay numbers, true/false, objects, lists)
def typedValue(String raw) {
    String t = raw == null ? '' : raw.trim()
    if (t.isEmpty()) return ''
    if (t.matches('-?\\d+')) { try { return Long.valueOf(t) } catch (NumberFormatException ignore) { return new BigInteger(t) } }
    if (t.matches('-?\\d+\\.\\d+')) return new BigDecimal(t)
    if (t == 'true' || t == 'false') return t == 'true'
    if (t == 'null') return null
    if (t.startsWith('{') || t.startsWith('[')) { try { return parseJson(t) } catch (Throwable ignore) { } }
    return raw
}

def resolveDeep(Map st, Map task, def node) {
    if (node instanceof CharSequence) {
        String str = node.toString()
        java.util.regex.Matcher tm = Pattern.compile('^\\s*_\\*([^*<>]+?)\\*_\\s*$').matcher(str)
        if (tm.matches()) return typedValue(varText(task, tm.group(1).trim()))
        return resolveText(st, task, str)
    }
    if (node instanceof Map) { Map o = new LinkedHashMap(); node.each { k, v -> o[k] = resolveDeep(st, task, v) }; return o }
    if (node instanceof Collection) return node.collect { resolveDeep(st, task, it) }
    return node
}

// <From_response_Step.path_r> : a value from an earlier response of this row;  <From_request_column_4> : a value of the request sheet (row 4, else this row)
String fromToken(Map st, Map task, String kind, String body) {
    String ref = body, suffix = ''
    int us = body.lastIndexOf('_')
    if (us > 0 && body.substring(us + 1).matches('\\d+|[A-Za-z]')) { ref = body.substring(0, us); suffix = body.substring(us + 1) }
    if (kind == 'request') {
        Map row = task.reqRow
        if (suffix.matches('\\d+')) {
            row = st.model.requestByNum[suffix as int]
            if (row == null) throw new IllegalStateException("<From_request_${body}>: the request sheet has no row ${suffix}.")
        }
        if (row != task.reqRow) {
            String other = row.v[ref]
            if (other == null) throw new IllegalStateException("<From_request_${body}>: the request sheet has no column '${ref}'.")
            return other
        }
        String hdr = requestHeader(task, ref)
        if (hdr == null) throw new IllegalStateException("<From_request_${body}>: the request sheet has no column '${ref}'.")
        return cellValue(st, task, hdr)
    }
    int dot = ref.indexOf('.')
    String stepName = dot > 0 ? ref.substring(0, dot) : ref
    String path = dot > 0 ? ref.substring(dot + 1) : ''
    Map resp = task.run.responses[stepName]
    if (resp == null) throw new IllegalStateException("<From_response_${body}>: step '${stepName}' has not run yet in this row.")
    Map hit = readResp(resp, path)
    if (!hit.found) throw new IllegalStateException("<From_response_${body}>: the response of '${stepName}' has no value at '${path}'.")
    return stringify(hit.value)
}

// <runscript(code)> runs Groovy code; <runscript(template:bfs.groovy, bfs:<From_request_createcase.bfsarendenummer_r>, other:text)> runs the script file
// from the Templates folder and gives it the named values: TS.Get("bfs") (or Runtime.Get("bfs")) and the plain variable bfs. The result is what the script returns.
// A name ending in .csx is looked up as .groovy (a C# script cannot run here).
String runScriptTag(Map st, Map task, String body) {
    String b = body.trim()
    if (!(b =~ /(?i)^template\s*:/)) return stringify(new GroovyShell(scriptBinding(st, task)).evaluate(body))
    List<String> parts = []
    StringBuilder cur = new StringBuilder()
    int depth = 0
    b.each { String ch ->
        if (ch == '<') depth++ else if (ch == '>' && depth > 0) depth--
        if (ch == ',' && depth == 0) { parts << cur.toString(); cur.setLength(0) } else cur.append(ch)
    }
    parts << cur.toString()
    String tpl = null
    Map args = new TreeMap(String.CASE_INSENSITIVE_ORDER)
    parts.each { String part ->
        int c = part.indexOf(':')
        if (c <= 0) return
        String k = part.substring(0, c).trim(), v = resolveText(st, task, part.substring(c + 1).trim())
        if (k.equalsIgnoreCase('template')) tpl = v else args[k] = v
    }
    boolean csx = tpl.toLowerCase().endsWith('.csx')
    String groovyName = csx ? tpl.substring(0, tpl.length() - 4) + '.groovy' : tpl
    File f = resolveFile(st.instanceDir, st.root, groovyName)               // for bfs.csx the Groovy version bfs.groovy is the one that runs
    if (f == null) {
        if (csx && resolveFile(st.instanceDir, st.root, tpl) != null) throw new IllegalStateException("<runscript>: '${tpl}' is a C# script and cannot run in JMeter. Create '${groovyName}' in the same folder with the same logic in Groovy (Runtime.Get(\"x\") works there; for example: def value = Runtime.Get(\"bfs\")?.toString() ?: ''  and  return value.startsWith('Ä20') ? value[3..-1] : value).")
        throw new IllegalStateException("<runscript>: the script '${tpl}' was not found in the Templates folder.")
    }
    String code = f.getText('UTF-8')
    if (code.startsWith('\uFEFF')) code = code.substring(1)
    code = code.replaceAll('\\bRuntime\\.(Text|Get|Set)\\(', 'TS.$1(')
    Binding bind = scriptBinding(st, task)
    Map vars = task.run.vars
    bind.setVariable('TS', [Text: { String n -> (args.containsKey(n) ? args[n] : (vars[n] ?: '')).toString() },
                            Get: { String n -> args.containsKey(n) ? args[n] : vars[n] },
                            Set: { String n, Object v -> vars[n] = v?.toString() }])
    args.each { k, v -> bind.setVariable(k.toString(), v) }
    return stringify(new GroovyShell(bind).evaluate(code))
}

Binding scriptBinding(Map st, Map task) {
    Binding b = new Binding()
    Map vars = task.run.vars
    b.setVariable('vars', vars)
    b.setVariable('responses', task.run.responses)
    b.setVariable('env', st.env)
    b.setVariable('log', log)
    // "TS" and not "Runtime": in Groovy, Runtime is java.lang.Runtime
    b.setVariable('TS', [Text: { String n -> (vars[n] ?: '').toString() }, Get: { String n -> vars[n] }, Set: { String n, Object v -> vars[n] = v?.toString() }])
    return b
}

// ================================================================ response values and JSON paths
def respJson(Map resp) {
    if (!resp.containsKey('jsonTried')) { resp.jsonTried = true; resp.json = resp.body ? parseJson(resp.body) : null }
    return resp.json
}

Map readResp(Map resp, String path) {
    String p = (path ?: '').trim()
    String k = p.toLowerCase()
    if (k.isEmpty() || k == 'body' || k == 'text') return [found: true, value: resp.body ?: '']
    if (k == 'statuscode' || k == 'status') return [found: resp.status != null, value: resp.status]
    if (k == 'elapsedms' || k == 'responsetime' || k == 'elapsed') return [found: true, value: resp.elapsed]
    if (k == 'output') return [found: resp.output != null, value: resp.output]
    if (k.startsWith('headers.') && resp.headers?.containsKey(k.substring(8))) return [found: true, value: resp.headers.get(k.substring(8))]   // else: a "headers" field of a JSON body
    def json = respJson(resp)
    if (json == null) return [found: false, value: null]
    return jsonGet(json, p)
}

Map jsonGet(def node, String path) {
    String p = (path ?: '').trim()
    if (p.startsWith('$')) p = p.substring(1)
    if (p.startsWith('.')) p = p.substring(1)
    if (p.isEmpty()) return [found: true, value: node]
    Matcher m = Pattern.compile('\\[(\\d+)\\]|\\[\'([^\']+)\'\\]|\\["([^"]+)"\\]|([^.\\[\\]]+)').matcher(p)
    def cur = node
    while (m.find()) {
        if (m.group(1) != null) {
            int i = m.group(1) as int
            if (!(cur instanceof List) || i >= cur.size()) return [found: false, value: null]
            cur = cur[i]
        } else {
            String key = m.group(2) ?: m.group(3) ?: m.group(4)
            if (!(cur instanceof Map)) return [found: false, value: null]
            def hit = cur.find { k, v -> k.toString() == key } ?: cur.find { k, v -> k.toString().equalsIgnoreCase(key) }
            if (hit == null) return [found: false, value: null]
            cur = hit.value
        }
    }
    return [found: true, value: cur]
}

// ================================================================ checks (response sheet) and extraction
List<Map> parseChecks(Map st, Map task) {
    List<Map> checks = []
    if (task.respRow == null) return checks
    Pattern bug = Pattern.compile('<bug:\\s*([^;>]*?)\\s*(?:;\\s*([^>]*))?>', Pattern.CASE_INSENSITIVE)
    st.model.assertCols.each { header ->
        String cell = task.respRow.v[header]
        Map hv = stripVerb(header)
        String ref = hv.rest
        int dot = ref.indexOf('.')
        if (cell == null || cell.trim().isEmpty()) {
            // ignoreempty=true (the default): a blank cell is no check; ignoreempty=false: the value must be empty
            String owner = dot > 0 ? ref.substring(0, dot) : ref
            Map stp = task.steps.find { it.name.equalsIgnoreCase(owner) }
            if (stp == null || stp.ignoreEmpty) return
            cell = '{empty}'
        }
        String verb = hv.verb
        String expected = cell
        Matcher vm = Pattern.compile('^\\s*\\{([^}]*)\\}(.*)$', Pattern.DOTALL).matcher(cell)
        if (vm.matches()) { verb = vm.group(1).split('\\|').collect { normVerb(it) }.join('|'); expected = vm.group(2) }
        boolean knownBug = false
        String bugText = ''
        Matcher bm = bug.matcher(expected)
        if (bm.find()) {
            List<String> envs = bm.group(1).split('[,|]').collect { it.trim().toLowerCase() }.findAll { it }
            knownBug = envs.isEmpty() || envs.contains('*') || envs.contains('all') || envs.contains(st.env.toLowerCase())
            bugText = bm.group(2) ?: ''
            expected = bm.replaceAll('').trim()
        }
        checks << [header: header, step: (dot > 0 ? ref.substring(0, dot) : ref), path: (dot > 0 ? ref.substring(dot + 1) : ''), verb: verb, expected: expected, knownBug: knownBug, bugText: bugText]
    }
    return checks
}

boolean numeric(String s) { return s != null && s.trim().matches('-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?') }

boolean eqValues(String a, String b) {
    if (a.equalsIgnoreCase('true') || a.equalsIgnoreCase('false')) if (b.equalsIgnoreCase('true') || b.equalsIgnoreCase('false')) return a.equalsIgnoreCase(b)
    if (numeric(a) && numeric(b)) return new BigDecimal(a.trim()).compareTo(new BigDecimal(b.trim())) == 0
    return a == b
}

int cmpValues(String a, String b) {
    if (numeric(a) && numeric(b)) return new BigDecimal(a.trim()).compareTo(new BigDecimal(b.trim()))
    return a.compareTo(b)
}

boolean verbHolds(String verb, boolean found, String actual, String expected) {
    String a = found ? (actual ?: '') : ''
    if (verb.contains('|')) return verb.split('\\|').any { verbHolds(it, found, actual, expected) }       // {eq|empty}: one of them is enough
    switch (verb) {
        case 'exists': return found
        case 'notexists': return !found
        case 'empty': return a.isEmpty()
        case 'notempty': return found && !a.isEmpty()
        case 'eq': return eqValues(a, expected)
        case 'ne': return !eqValues(a, expected)
        case 'contains': return a.contains(expected)
        case 'notcontains': return !a.contains(expected)
        case 'startswith': return a.startsWith(expected)
        case 'endswith': return a.endsWith(expected)
        case 'regex': return Pattern.compile(expected, Pattern.DOTALL).matcher(a).find()
        case 'notregex': return !Pattern.compile(expected, Pattern.DOTALL).matcher(a).find()
        case 'lt': return cmpValues(a, expected) < 0
        case 'le': return cmpValues(a, expected) <= 0
        case 'gt': return cmpValues(a, expected) > 0
        case 'ge': return cmpValues(a, expected) >= 0
        default: throw new IllegalArgumentException("unknown check verb '${verb}'")
    }
}

void runChecks(Map st, Map task, Map step, Map r) {
    Map resp = task.run.responses[step.name]
    List<Map> mine = step.assertOn ? task.checks.findAll { it.step.equalsIgnoreCase(step.name) } : []
    if (resp == null) return
    mine.each { c ->
        Map res = [header: c.header, verb: c.verb, expected: c.expected, actual: '', result: 'PASS', note: '']
        try {
            String expected = resolveText(st, task, c.expected)
            res.expected = expected
            Map hit = readResp(resp, c.path)
            res.actual = hit.found ? stringify(hit.value) : '(missing)'
            boolean ok = verbHolds(c.verb, hit.found, hit.found ? stringify(hit.value) : '', expected)
            if (!ok) {
                if (c.knownBug) { res.result = 'BUG'; res.note = c.bugText ? "known bug: ${c.bugText}" : 'known bug' }
                else { res.result = 'FAIL'; res.note = "expected ${c.verb} '${expected}', got '${res.actual}'" }
            }
        } catch (Throwable t) { res.result = 'FAIL'; res.note = "check could not be evaluated: ${t.message}" }
        r.checks << res
    }
    // "name=Step.path" lines in the extractvariable column: stored for the steps after this one
    String ex = task.respRow?.v?.get('extractvariable')
    if (ex) ex.split('[\\n;]').each { line ->
        int eq = line.indexOf('=')
        if (eq <= 0) return
        String name = line.substring(0, eq).trim(), src = line.substring(eq + 1).trim()
        int dot = src.indexOf('.')
        String stepName = dot > 0 ? src.substring(0, dot) : src
        if (!stepName.equalsIgnoreCase(step.name)) return
        Map hit = readResp(resp, dot > 0 ? src.substring(dot + 1) : '')
        if (hit.found) task.run.vars[name] = stringify(hit.value)
    }
}

// ================================================================ step executors
def clientFor(Map st, Map task) {
    if (task.run.client == null) {
        // Apache HttpClient 4.x is part of JMeter (lib/httpclient-4.5.x.jar), so this also runs on Java 8. One client (with its own cookie jar) per row.
        // Windows integrated authentication (Negotiate / NTLM / Kerberos with the logged-on Windows user): used when httpclient-win and JNA are in lib
        // (setup-libs.ps1 adds them) and the runner is on Windows. It only does something when the server answers 401 with such a challenge.
        def b = null
        boolean integrated = false
        if (!P('ts.winauth', 'true').equalsIgnoreCase('false')) {
            try {
                Class win = Class.forName('org.apache.http.impl.client.WinHttpClients')
                if (win.isWinAuthAvailable()) { b = win.custom(); integrated = true }
            } catch (Throwable ignore) { }
        }
        if (b == null) b = org.apache.http.impl.client.HttpClients.custom()
        if (!st.winAuthNoted) {
            st.winAuthNoted = true
            note(st, 'INFO', integrated ? 'Windows integrated authentication is on (the logged-on Windows user answers Negotiate / NTLM challenges).'
                                        : 'Windows integrated authentication is off (httpclient-win and JNA are not in JMeter\'s lib folder, or this is not Windows).')
        }
        b.setDefaultCookieStore(new org.apache.http.impl.client.BasicCookieStore())
            .setRedirectStrategy(org.apache.http.impl.client.LaxRedirectStrategy.INSTANCE)
            .setDefaultRequestConfig(org.apache.http.client.config.RequestConfig.custom().setCookieSpec(org.apache.http.client.config.CookieSpecs.STANDARD).build())
            .disableAutomaticRetries()
        if (st.insecure) b.setSSLContext(trustAllContext()).setSSLHostnameVerifier(org.apache.http.conn.ssl.NoopHostnameVerifier.INSTANCE)
        task.run.client = b.build()
    }
    return task.run.client
}

// the request object for any verb (GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS, or something else)
def newRequest(String verb, String url, boolean hasBody) {
    switch (verb) {
        case 'GET': if (!hasBody) return new org.apache.http.client.methods.HttpGet(url); break
        case 'HEAD': if (!hasBody) return new org.apache.http.client.methods.HttpHead(url); break
        case 'OPTIONS': if (!hasBody) return new org.apache.http.client.methods.HttpOptions(url); break
        case 'DELETE': if (!hasBody) return new org.apache.http.client.methods.HttpDelete(url); break
        case 'POST': return new org.apache.http.client.methods.HttpPost(url)
        case 'PUT': return new org.apache.http.client.methods.HttpPut(url)
        case 'PATCH': return new org.apache.http.client.methods.HttpPatch(url)
    }
    URI uri = URI.create(url)
    String m = verb
    if (hasBody) return new org.apache.http.client.methods.HttpEntityEnclosingRequestBase() { { setURI(uri) }; String getMethod() { return m } }
    return new org.apache.http.client.methods.HttpRequestBase() { { setURI(uri) }; String getMethod() { return m } }
}

javax.net.ssl.SSLContext trustAllContext() {
    def trustAll = [new javax.net.ssl.X509TrustManager() {
        void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
        void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
        java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0] }
    }] as javax.net.ssl.TrustManager[]
    def ctx2 = javax.net.ssl.SSLContext.getInstance('TLS')
    ctx2.init(null, trustAll, new java.security.SecureRandom())
    return ctx2
}

void runHttp(Map st, Map task, Map step, Map r, boolean graphql) {
    String url = resolveText(st, task, step.url)
    if (!url) throw new IllegalStateException('The step has no targeturl.')
    String base = resolveText(st, task, st.envVars['baseurl'] ?: st.envVars['url'] ?: '')
    if (url.startsWith('/') && base) url = (base.endsWith('/') ? base.substring(0, base.length() - 1) : base) + url
    String rawText = loadTemplateText(st, step)
    if (graphql && !rawText) {
        // no template and no inline text: a query file named in stepconfig
        def qf = jget(step.cfg, 'queryfile') ?: jget(step.cfg, 'query_file') ?: jget(step.cfg, 'file') ?: jget(step.cfg, 'path')
        def qi = jget(step.cfg, 'query')
        if (qf) {
            File f = resolveFile(st.instanceDir, st.root, resolveText(st, task, qf.toString()))
            if (f == null) throw new IllegalStateException("Query file '${qf}' was not found (looked in the instance folder, its Templates folder and the root).")
            rawText = f.getText('UTF-8')
        } else if (qi instanceof CharSequence) rawText = qi.toString()
    }
    String text = resolveText(st, task, rawText)
    String body = text
    // like the original tool: empty members are always left out of a JSON request body (the ignoreempty column is about the response / assert side)
    if (text.trim().startsWith('{') || text.trim().startsWith('[')) {
        def tree = parseJson(text)
        // an unquoted placeholder without a value ("isPrimary": _isPrimary_  ->  "isPrimary": ) is an empty value, not a syntax error
        if (tree == null) tree = parseJson(text.replaceAll(':\\s*(?=[,}\\]])', ': null'))
        if (tree != null) body = prettyJson(pruneEmpty(tree), 0)
        else if (!graphql) note(st, 'WARN', "ignoreempty: the request body of '${step.name}' is not valid JSON after the placeholders were replaced, so empty values were NOT removed.")
    }
    if (graphql) {
        if (text.trim().startsWith('{') && text.contains('"query"')) body = text
        else {
            Map payload = [query: text]
            def op = jget(step.cfg, 'operationName')
            if (op) payload.operationName = resolveText(st, task, op.toString())
            def gv = jget(step.cfg, 'variables')
            if (gv instanceof CharSequence) {
                // parse first, so that "_*column*_" can give a number; fall back to text replacement when the JSON only becomes valid afterwards
                try { gv = resolveDeep(st, task, parseJson(gv.toString())) } catch (Throwable ignore) { gv = parseJson(resolveText(st, task, gv.toString())) }
            } else if (gv != null) gv = resolveDeep(st, task, gv)
            if (gv != null) payload.variables = gv
            body = new groovy.json.JsonGenerator.Options().disableUnicodeEscaping().build().toJson(payload)
        }
    }
    String verb = (step.verb ?: (body ? 'POST' : 'GET')).toUpperCase()
    if (graphql && !step.verb) verb = 'POST'
    Map headers = new TreeMap(String.CASE_INSENSITIVE_ORDER)
    step.hdrCols.each { k, v -> String hv = resolveText(st, task, v); if (hv) headers[k] = hv }       // config columns header_Accept, header_X-Correlation-Id ...
    def hdr = jget(step.cfg, 'headers')
    if (hdr instanceof Map) hdr.each { k, v -> headers[k.toString()] = resolveText(st, task, v?.toString()) }
    String ctype = contentTypeFor(step.ctype ?: (jget(step.cfg, 'contentType')?.toString() ?: (body ? 'application/json' : '')))
    // placeholders like _serie_ that no column of the request sheet matched: say so, with the columns that were found
    if (body) {
        Matcher um = Pattern.compile('(?<![A-Za-z0-9])_[A-Za-z][A-Za-z0-9.]*_(?![A-Za-z0-9])').matcher(body)
        Set<String> left = new LinkedHashSet<String>()
        while (um.find()) left << um.group()
        if (left) note(st, 'WARN', "Placeholders not replaced in the request: ${left.join(', ')}. The variables of step '${step.name}' are: ${task.run.vars.keySet().join(', ')}")
    }
    if (ctype && body && !headers.containsKey('content-type')) headers['Content-Type'] = ctype
    long timeoutMs = (((step.timeout ?: DEFAULT_TIMEOUT_SECONDS).toString().toBigDecimal()) * 1000).longValue()

    def rb = newRequest(verb, url, body as boolean)
    headers.each { k, v ->
        if (k.equalsIgnoreCase('content-length') || k.equalsIgnoreCase('transfer-encoding')) note(st, 'WARN', "Header '${k}' is set by the HTTP client itself and was left out.")
        else rb.setHeader(k, v)
    }
    if (body) rb.setEntity(new org.apache.http.entity.StringEntity(body, StandardCharsets.UTF_8))
    rb.setConfig(org.apache.http.client.config.RequestConfig.custom().setConnectTimeout(30000).setConnectionRequestTimeout(30000)
        .setSocketTimeout((int) Math.min(timeoutMs, Integer.MAX_VALUE)).setCookieSpec(org.apache.http.client.config.CookieSpecs.STANDARD).build())
    r.url = url; r.verb = verb
    r.request = "${verb} ${url}\n" + headers.collect { k, v -> k + ': ' + (isSecretKey(k) ? '***' : v) }.join('\n') + (body ? "\n\n${body}" : '')
    Map resp = [status: null, body: '', headers: [:], elapsed: 0L, output: null]
    task.run.responses[step.name] = resp
    long t0 = System.currentTimeMillis()
    r.startMs = t0
    // overall limit: the read timeout alone would let a slowly trickling answer run on, so the request is also aborted after the timeout
    def timedOut = new java.util.concurrent.atomic.AtomicBoolean(false)
    def timer = new java.util.Timer(true)
    timer.schedule({ timedOut.set(true); rb.abort() } as TimerTask, timeoutMs)
    try {
        def hr = clientFor(st, task).execute(rb)
        try {
            resp.status = hr.statusLine.statusCode
            byte[] data = hr.entity != null ? org.apache.http.util.EntityUtils.toByteArray(hr.entity) : new byte[0]
            resp.body = new String(data, StandardCharsets.UTF_8)
            hr.allHeaders.each { h -> String hn = h.name.toLowerCase(); if (!resp.headers.containsKey(hn)) resp.headers[hn] = h.value ?: '' }
        } finally {
            try { hr.close() } catch (Throwable ignore) { }
        }
        resp.elapsed = System.currentTimeMillis() - t0
        r.status = resp.status
        // CaseQL step: like the original tool, "forms":[{"fields":[{"name":..,"value":..}]}] becomes "forms":{"name":"value", ...}
        if (step.type == 'caseql' && resp.body && resp.body.contains('"forms"')) {
            def tree = parseJson(resp.body)
            if (tree != null) resp.body = jsonText(flattenFormsNode(tree))
        }
        r.response = resp.body
    } catch (java.io.IOException e) {
        resp.elapsed = System.currentTimeMillis() - t0
        if (timedOut.get() || e instanceof java.net.SocketTimeoutException || e instanceof org.apache.http.conn.ConnectTimeoutException)
            throw new IllegalStateException("timed out after ${timeoutMs} ms (the server may still be working on the request)")
        throw e
    } finally {
        timer.cancel()
        r.endMs = System.currentTimeMillis()
    }
}

void runFile(Map st, Map task, Map step, Map r) {
    def cfg = step.cfg
    String action = (jget(cfg, 'action') ?: 'write').toString().toLowerCase()
    String pathText = resolveText(st, task, (jget(cfg, 'path') ?: step.url ?: '').toString())
    if (!pathText) throw new IllegalStateException("The File step has no path (set \"path\" in stepconfig).")
    File f = new File(pathText).isAbsolute() ? new File(pathText) : new File(st.instanceDir, pathText)
    Map resp = [status: null, body: '', headers: [:], elapsed: 0L, output: null]
    task.run.responses[step.name] = resp
    r.request = "${action} ${f}"
    r.startMs = System.currentTimeMillis()
    try {
        String out = ''
        switch (action) {
            case 'write': case 'append':
                String content = resolveText(st, task, loadTemplateText(st, step) ?: (jget(cfg, 'content')?.toString() ?: ''))
                f.parentFile?.mkdirs()
                if (action == 'write') f.setText(content, 'UTF-8') else f.append(content, 'UTF-8')
                out = f.path; break
            case 'read': out = f.getText('UTF-8'); break
            case 'exists': out = f.exists().toString(); break
            case 'delete': out = f.delete().toString(); break
            case 'mkdir': out = f.mkdirs().toString(); break
            case 'copy': case 'move':
                String to = resolveText(st, task, (jget(cfg, 'target') ?: jget(cfg, 'destination') ?: '').toString())
                if (!to) throw new IllegalStateException("The ${action} action needs \"target\" in stepconfig.")
                File dest = new File(to).isAbsolute() ? new File(to) : new File(st.instanceDir, to)
                dest.parentFile?.mkdirs()
                if (action == 'copy') Files.copy(f.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                else Files.move(f.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                out = dest.path; break
            default: throw new IllegalStateException("Unknown File action '${action}' (write, append, read, exists, delete, mkdir, copy, move).")
        }
        resp.output = out; resp.body = out; r.response = out
    } finally {
        r.endMs = System.currentTimeMillis()
        resp.elapsed = r.endMs - r.startMs
    }
}

void runScript(Map st, Map task, Map step, Map r) {
    String code = loadTemplateText(st, step)
    if (!code.trim()) throw new IllegalStateException('The Script step has no code (Template file or "inline" in stepconfig).')
    List<String> names = task.run.vars.keySet().collect { it.toString() }.findAll { it }.sort { -it.length() }
    code = code.replaceAll('\\bRuntime\\.(Text|Get|Set)\\(', 'TS.$1(')      // a script written for the C# runner
    if (names) code = code.replaceAll('(?i)_(' + names.collect { Pattern.quote(it) }.join('|') + ')_') { all, n -> "TS.Text(\"${n}\")" }
    Map resp = [status: null, body: '', headers: [:], elapsed: 0L, output: null]
    task.run.responses[step.name] = resp
    r.request = code
    r.startMs = System.currentTimeMillis()
    try {
        def result
        try { result = new GroovyShell(scriptBinding(st, task)).evaluate(code) }
        catch (org.codehaus.groovy.control.CompilationFailedException e) {
            throw new IllegalStateException("The script is not valid Groovy (a workbook written for the C# runner has to be rewritten): ${e.message.readLines().take(3).join(' | ')}")
        }
        resp.output = stringify(result); resp.body = resp.output; r.response = resp.output
    } finally {
        r.endMs = System.currentTimeMillis()
        resp.elapsed = r.endMs - r.startMs
    }
}

Map executeStep(Map st, Map task, Map step) {
    Map r = [ok: true, status: null, message: '', request: '', response: '', url: '', verb: '', startMs: 0L, endMs: 0L, checks: [], bug: false, error: null]
    try {
        scopeVars(st, task, step)
        if (step.wait > 0) Thread.sleep(step.wait as long)
        switch (step.type) {
            case 'http': runHttp(st, task, step, r, false); break
            case 'graphql': case 'caseql': runHttp(st, task, step, r, true); break
            case 'file': runFile(st, task, step, r); break
            case 'script': case 'groovy': runScript(st, task, step, r); break
            default: throw new IllegalStateException("Step type '${step.typeRaw}' is not supported by the JMeter runner (HTTP, GraphQL, File and Script are).")
        }
    } catch (Throwable t) {
        r.ok = false
        r.error = (t.message ?: t.class.simpleName)
        if (r.startMs == 0L) r.startMs = System.currentTimeMillis()
        if (r.endMs == 0L) r.endMs = System.currentTimeMillis()
        if (!task.run.responses.containsKey(step.name)) task.run.responses[step.name] = [status: null, body: '', headers: [:], elapsed: 0L, output: null]
    }
    if (r.error == null) {
        runChecks(st, task, step, r)
        boolean statusChecked = task.checks.any { it.step.equalsIgnoreCase(step.name) && it.path.equalsIgnoreCase('statuscode') } || step.expectedStatus
        if (step.expectedStatus && r.status != null && !step.expectedStatus.contains(r.status)) { r.ok = false; r.error = "HTTP ${r.status}, expected ${step.expectedStatus.join(' or ')} (expectedstatus in the config sheet)" }
        else if (!statusChecked && r.status != null && r.status >= 400) { r.ok = false; r.error = "HTTP ${r.status} (add a statusCode check in the response sheet if this is expected)" }
        long failed = r.checks.count { it.result == 'FAIL' }
        if (failed > 0) { r.ok = false; r.error = r.checks.findAll { it.result == 'FAIL' }.collect { "${it.header}: ${it.note}" }.join('; ') }
        r.bug = r.ok && r.checks.any { it.result == 'BUG' }
    }
    r.message = r.ok ? (r.bug ? 'passed (known bug)' : 'passed') : r.error
    return r
}

// ================================================================ the three entry functions
void tsInit() {
    props.put('ts.more', 'false')
    props.remove('ts.state')
    long t0 = System.currentTimeMillis()
    Map st = [logLines: [], totals: [rows: 0, steps: 0, passed: 0, failed: 0, bugs: 0, skipped: 0, failedRows: 0], histFiles: [], taskIdx: 0, runId: LocalDateTime.now().format(DateTimeFormatter.ofPattern('yyyyMMdd-HHmmss'))]
    try {
        Map sel = chooseSelection()
        if (sel == null) {
            SampleResult.setSampleLabel('TsRunner init (cancelled)')
            SampleResult.setResponseData('Cancelled in the selection window. Nothing was run.', 'UTF-8')
            SampleResult.setSuccessful(true)
            SampleResult.setStopTest(true)
            return
        }
        File root = new File(sel.root)
        File instanceDir = new File(suitesDir(root) ?: new File(root, 'Suites'), sel.instance)
        File xlsx = findWorkbook(instanceDir)
        if (xlsx == null) throw new IllegalStateException("No workbook in ${instanceDir}")
        Map app = loadApp(root)
        Map model = readModel(xlsx)
        Map v = validateModel(model, instanceDir, root)
        if (v.errors) throw new IllegalStateException("The workbook has problems:\n- " + v.errors.join('\n- '))
        st << [root: root, instanceDir: instanceDir, instance: sel.instance, env: sel.env, model: model, envVars: envVariables(app, sel.env), sel: sel,
               insecure: P('ts.insecure', 'false').equalsIgnoreCase('true')]
        if (st.insecure) System.setProperty('jdk.internal.httpclient.disableHostnameVerification', 'true')
        ['History', 'Logs', 'Results'].each { new File(instanceDir, it).mkdirs() }
        Map q = buildQueue(model, sel)
        st.queue = q.queue
        q.unknownRows.each { note(st, 'WARN', "Selected ${it} does not exist and is skipped.") }
        v.warnings.each { note(st, 'WARN', it) }
        note(st, 'INFO', "Run ${st.runId}: instance ${sel.instance}, environment ${sel.env}, ${st.queue.size()} row(s) in ${sel.tcs.size()} testcase(s)")
        note(st, 'INFO', "History files go to ${new File(instanceDir, 'History')}\\${st.env}\\passed or \\failed")
        if (!st.queue) throw new IllegalStateException('Nothing to run: the selection matches no data rows.')
        props.put('ts.state', st)
        props.put('ts.more', advance(st) ? 'true' : 'false')
        SampleResult.setSampleLabel("TsRunner init (${st.queue.size()} rows)")
        SampleResult.setResponseData(st.logLines.join('\n'), 'UTF-8')
        SampleResult.setSuccessful(true)
    } catch (Throwable t) {
        props.put('ts.more', 'false')
        note(st, 'ERROR', "Cannot start: ${t.message}")
        SampleResult.setSampleLabel('TsRunner init (failed)')
        SampleResult.setResponseData("Cannot start: ${t.message}", 'UTF-8')
        SampleResult.setResponseMessage(t.message ?: 'failed')
        SampleResult.setSuccessful(false)
        SampleResult.setStopTest(true)
    }
}

// the dontrun column of the request sheet: names of the steps that are not run for this row (true / all / * = every step)
String dontRunReason(Map task, Map step) {
    String d = (task.reqRow.v['dontrun'] ?: '').trim()
    if (!d) return null
    List<String> names = d.split('[,;|\\s]+').collect { it.toLowerCase() }.findAll { it }
    if (names.contains(step.name.toLowerCase())) return 'request.dontrun'
    if (names.any { it in ['true', 'yes', 'all', '*', '1'] }) return 'request.dontrun = ' + d
    return null
}

void tsStep() {
    Map st = props.get('ts.state')
    if (st == null || !advance(st)) {
        props.put('ts.more', 'false')
        SampleResult.setSampleLabel('TsRunner (nothing left to run)')
        SampleResult.setSuccessful(true)
        return
    }
    Map task = st.queue[st.taskIdx]
    Map step = task.steps[task.stepIdx]
    String skip = dontRunReason(task, step)
    if (skip) {
        task.stepIdx++; task.skippedSteps++
        note(st, 'INFO', "TC${task.tc} ${task.tcName} / ${task.dataId} / ${step.name}: step skipped (${skip})")
        SampleResult.setSampleLabel("TC${task.tc} ${task.tcName} / ${task.dataId} / ${step.name} (skipped)".toString())
        SampleResult.setSuccessful(true)
        SampleResult.setResponseData(skip, 'UTF-8')
        props.put('ts.more', advance(st) ? 'true' : 'false')
        return
    }
    Map r = executeStep(st, task, step)
    task.stepIdx++
    if (!r.ok) { task.stats.failed++; if (step.stop) { task.stopped = true; note(st, 'WARN', "TC${task.tc} / ${task.dataId}: stopping the row after '${step.name}' (stoponfailure)") } }
    else if (r.bug) task.stats.bugs++ else task.stats.passed++
    task.results << [step: step, r: r]
    note(st, r.ok ? 'INFO' : 'ERROR', "TC${task.tc} ${task.tcName} / ${task.dataId} / ${step.name}: ${r.message}")

    SampleResult.setSampleLabel("TC${task.tc} ${task.tcName} / ${task.dataId} / ${step.name}".toString())
    SampleResult.setSamplerData(maskSecrets(r.request ?: ''))
    SampleResult.setResponseData(r.response ?: (r.error ?: ''), 'UTF-8')
    SampleResult.setResponseCode(r.status != null ? r.status.toString() : (r.ok ? '200' : '500'))
    SampleResult.setResponseMessage(r.message)
    SampleResult.setStartTime(r.startMs)
    SampleResult.setEndTime(r.endMs)
    SampleResult.setSuccessful(r.ok)
    props.put('ts.more', advance(st) ? 'true' : 'false')
}

void tsReport() {
    Map st = props.get('ts.state')
    if (st == null) {
        SampleResult.setSampleLabel('TsRunner report')
        SampleResult.setResponseData('Nothing was run.', 'UTF-8')
        SampleResult.setSuccessful(true)
        return
    }
    st.queue.each { t -> if (t.began && !t.finished) finishTask(st, t) }
    Map t = st.totals
    String summary = "Run ${st.runId}: instance ${st.instance}, environment ${st.env}\n" +
        "Rows: ${t.rows} (${t.failedRows} with failures)   Steps run: ${t.steps}   passed: ${t.passed}   known bugs: ${t.bugs}   failed: ${t.failed}   not run: ${t.skipped}\n" +
        "History files (${st.histFiles.size()}):\n" + st.histFiles.collect { "  ${it}" }.join('\n')
    note(st, 'INFO', summary)
    try {
        new File(st.instanceDir, "Results/${st.runId}-summary.txt").setText(summary + '\n', 'UTF-8')
        new File(st.instanceDir, "Logs/${st.runId}.log").setText(st.logLines.join('\n') + '\n', 'UTF-8')
    } catch (Throwable e) { log.warn("TsRunner: could not write summary/log: ${e.message}") }
    SampleResult.setSampleLabel('TsRunner report')
    SampleResult.setResponseData(summary + "\nLog: ${new File(st.instanceDir, 'Logs/' + st.runId + '.log')}", 'UTF-8')
    SampleResult.setSuccessful(true)      // informational: the failed steps are already counted as their own samples
    SampleResult.setResponseMessage(t.failed == 0 ? 'all passed' : "${t.failed} step(s) failed, ${t.bugs} known bug(s)")
    props.remove('ts.state')
}

// ================================================================ history workbook (one per row)
void writeSheet(def wb, String name, List<String> headers, List<List> rows) {
    def sh = wb.createSheet(name)
    def hr = sh.createRow(0)
    headers.eachWithIndex { h, i -> hr.createCell(i).setCellValue(h) }
    rows.eachWithIndex { cells, ri ->
        def row = sh.createRow(ri + 1)
        cells.eachWithIndex { v, ci -> if (v != null) row.createCell(ci).setCellValue(cap(v)) }
    }
}

void writeHistory(Map st, Map task) {
    def wb = new XSSFWorkbook()
    try {
        String ident = ''
        List<List> cfgRows = [], reqRows = [], respRows = [], checkRows = [], valueRows = []
        List<String> reqVarCols = st.model.reqHeaders.findAll { !RESERVED_COLS.contains(it.toLowerCase()) }
        int seq = 0
        task.results.each { item ->
            Map s = item.step, r = item.r
            seq++
            Map vars = task.run.vars
            cfgRows << [st.runId, 1, st.env, task.tc, task.tcName, s.name, s.typeRaw, seq, s.template, r.url ?: s.url, s.verb, s.ctype, s.wait, maskSecrets(s.cfgText)]
            reqRows << ([st.runId, 1, st.env, task.tc, task.tcName, task.dataId, s.name] + reqVarCols.collect { histCell(task, it) })
            respRows << [st.runId, 1, st.env, task.tc, task.tcName, task.dataId, s.name, r.status, (r.endMs - r.startMs), r.ok ? (r.bug ? 'BUG' : 'PASS') : 'FAIL', r.message, r.response]
            r.checks.each { c -> checkRows << [st.runId, st.env, task.tc, task.dataId, s.name, c.header, c.verb, c.expected, c.actual, c.result, c.note] }
            reqVarCols.each { n -> valueRows << [st.runId, task.tc, task.tcName, task.dataId, 1, st.env, s.name, n, histCell(task, n)] }
        }
        writeSheet(wb, 'Config', ['runid', 'iteration', 'environment', 'testcaseindex', 'testcase', 'stepname', 'steptype', 'sequenceorder', 'templetsource', 'targeturl', 'verb', 'contenttype', 'wait', 'stepconfig'], cfgRows)
        writeSheet(wb, 'Request', ['runid', 'iteration', 'environment', 'testcaseindex', 'testcase', 'dataid', 'stepname'] + reqVarCols, reqRows)
        writeSheet(wb, 'Response', ['runid', 'iteration', 'environment', 'testcaseindex', 'testcase', 'dataid', 'stepname', 'statuscode', 'elapsedms', 'result', 'message', 'response'], respRows)
        writeSheet(wb, 'Assertions', ['runid', 'environment', 'testcaseindex', 'dataid', 'stepname', 'check', 'verb', 'expected', 'actual', 'result', 'note'], checkRows)
        writeSheet(wb, 'ResolvedValues', ['runid', 'testcaseindex', 'testcase', 'dataid', 'iteration', 'environment', 'stepname', 'cell', 'value'], valueRows)
        // History\<environment>\passed or failed (a row with any failed step is "failed")
        File dir = new File(new File(new File(st.instanceDir, 'History'), safeName(st.env)), task.stats.failed > 0 ? 'failed' : 'passed')
        dir.mkdirs()
        File out = new File(dir, safeName("${st.instance}_${st.runId}_tc${task.tc}_${task.dataId}_${st.env}") + '.xlsx')
        out.withOutputStream { wb.write(it) }
        st.histFiles << out.path
        note(st, 'INFO', "History file: ${out.path}")
    } finally {
        wb.close()
    }
}
