/*
 * Edits the Config tab (change a cell, add a step, delete a step), saves, and presses the Open buttons.
 * Needs a display: xvfb-run -a java -Dts.test.home=. -cp "lib/*" groovy.ui.GroovyMain test/dialog_config_test.groovy
 * Afterwards check the workbook with python (see run-tests.sh).
 *
 * (header of the file this was made from:)
 * Drives the selection window of TsRunner.groovy by script (needs a display; on a server: xvfb-run -a java ... ):
 *
 *     xvfb-run -a java -Dts.test.home=. -cp "lib/*" groovy.ui.GroovyMain test/dialog_test.groovy run|cancel
 *
 * "run": changes the environment, unticks testcases 3 and 4 and row b of testcase 1, presses Validate, then Run.
 * "cancel": presses Cancel.
 */
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.SwingUtilities

class StubSample {
    String label = '', data = '', msg = ''
    boolean ok = true, stop = false
    void setSampleLabel(String s) { label = s }
    void setResponseData(String d, String enc) { data = d }
    void setResponseCode(String c) { }
    void setResponseMessage(String m) { msg = m }
    void setSuccessful(boolean b) { ok = b }
    void setStopTest(boolean b) { stop = b }
    void setStartTime(long l) { }
    void setEndTime(long l) { }
    void setSamplerData(String s) { }
}
class StubLog {
    void info(String s) { println "   [info]  ${s}".take(200) }
    void warn(String s) { println "   [warn]  ${s}".take(200) }
    void error(String s) { println "   [error] ${s}".take(200) }
}

String mode = args.length > 0 ? args[0] : 'run'
File home = new File(System.getProperty('ts.test.home', '.')).canonicalFile
File root = new File(home, 'test/fixture')
new File(home, 'ts-last-selection.properties').delete()

List<Component> all(Component c) {
    List<Component> out = [c]
    if (c instanceof Container) c.components.each { out.addAll(all(it)) }
    return out
}
def onEdt = { Closure c -> SwingUtilities.invokeAndWait({ c() } as Runnable) }

Thread driver = Thread.start {
    JDialog dlg = null
    for (int i = 0; i < 100 && dlg == null; i++) {
        Thread.sleep(100)
        dlg = Window.windows.find { it instanceof JDialog && it.visible && it.title.startsWith('TsRunner') } as JDialog
    }
    if (dlg == null) { println 'DRIVER: dialog never appeared'; System.exit(2) }
    Thread.sleep(500)
    List<Component> comps = all(dlg)
    def btn = { String n -> comps.find { it instanceof JButton && it.name == n } as JButton }
    def table = comps.find { it instanceof javax.swing.JTable } as javax.swing.JTable
    def tabs = comps.find { it instanceof javax.swing.JTabbedPane } as javax.swing.JTabbedPane
    def status = { comps.findAll { it instanceof JLabel && it.text?.startsWith('<html>') }.collect { it.text.replaceAll('<[^>]+>', ' ').trim() }.join(' | ') }
    def cols = { (0..<table.columnCount).collect { table.getColumnName(it) } }
    onEdt { tabs.setSelectedIndex(1) }
    println "DRIVER: config columns = ${cols()}"
    println "DRIVER: config rows = ${table.rowCount}, save enabled = ${btn('cfgSave').enabled}"
    int wait = cols().findIndexOf { it == 'wait' }
    int url = cols().findIndexOf { it == 'targeturl' }
    onEdt { table.model.setValueAt('777', 0, wait) }
    println "DRIVER: after edit, save enabled = ${btn('cfgSave').enabled}"
    onEdt { btn('cfgAdd').doClick() }
    int added = table.rowCount - 1
    int name = cols().findIndexOf { it == 'stepname' }
    onEdt { table.model.setValueAt('AddedStep', added, name); table.model.setValueAt('/added', added, url) }
    onEdt { table.getSelectionModel().setSelectionInterval(1, 1) }
    String deleted = table.model.getValueAt(1, name)
    println "DRIVER: will delete step '${deleted}'"
    // the delete asks for confirmation: press OK from another thread
    Thread.start {
        for (int i = 0; i < 50; i++) {
            Thread.sleep(100)
            def d = Window.windows.find { it instanceof JDialog && it.visible && it.title == 'Delete step' }
            if (d) { all(d).find { it instanceof JButton && it.text == 'OK' }.doClick(); return }
        }
    }
    onEdt { btn('cfgDelete').doClick() }
    Thread.sleep(600)
    println "DRIVER: rows now = ${table.rowCount}"
    onEdt { btn('cfgSave').doClick() }
    Thread.sleep(800)
    println "DRIVER: after save, rows = ${table.rowCount}, save enabled = ${btn('cfgSave').enabled}"
    println "DRIVER: status = ${status()}"
    ['workbook', 'history', 'log', 'summary', 'historyDir', 'suiteDir'].each { k ->
        onEdt { btn('open_' + k).doClick() }
        Thread.sleep(300)
        println "DRIVER: open ${k}: ${status()}".take(260)
    }
    onEdt { btn('cancel').doClick() }
}

Properties props = new Properties()
props.setProperty('ts.gui', 'true')
props.setProperty('ts.root', root.path)
props.setProperty('ts.home', home.path)
StubSample sr = new StubSample()
new GroovyShell(this.class.classLoader, new Binding([props: props, log: new StubLog(), SampleResult: sr, Parameters: 'init'])).evaluate(new File(home, 'TsRunner.groovy'))
driver.join()
