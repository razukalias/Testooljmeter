/*
 * Runs TsRunner.groovy outside JMeter, the way JMeter's three JSR223 samplers call it (init, then step until ts.more is false, then report),
 * with a small stand-in for JMeter's SampleResult / props / log. Run it with:
 *
 *     java -cp "lib/*" groovy.ui.GroovyMain test/harness.groovy [env] [root]
 *
 * (needs the mock server: python3 test/mock_server.py, and the fixture: python3 test/make_fixture.py)
 */
class StubSample {
    String label = '', data = '', code = '', msg = '', samplerData = ''
    boolean ok = true, stop = false
    long start, end
    void setSampleLabel(String s) { label = s }
    void setResponseData(String d, String enc) { data = d }
    void setResponseCode(String c) { code = c }
    void setResponseMessage(String m) { msg = m }
    void setSuccessful(boolean b) { ok = b }
    void setStopTest(boolean b) { stop = b }
    void setStartTime(long l) { start = l }
    void setEndTime(long l) { end = l }
    void setSamplerData(String s) { samplerData = s }
}

class StubLog {
    void info(String s) { println "   [info]  ${s}".take(240) }
    void warn(String s) { println "   [warn]  ${s}".take(240) }
    void error(String s) { println "   [error] ${s}".take(240) }
}

String env = args.length > 0 ? args[0] : 't'
File home = new File(System.getProperty('ts.test.home', new File('.').absolutePath))
File script = new File(home, 'TsRunner.groovy')
File root = new File(args.length > 1 ? args[1] : new File(home, 'test/fixture').path)

Properties props = new Properties()
props.setProperty('ts.gui', 'false')
props.setProperty('ts.root', root.path)
props.setProperty('ts.instance', 'Demo')
props.setProperty('ts.env', env)
props.setProperty('ts.home', home.path)
['testcases', 'rows'].each { k -> if (System.getProperty('ts.' + k)) props.setProperty('ts.' + k, System.getProperty('ts.' + k)) }

def call = { String cmd ->
    StubSample sr = new StubSample()
    Binding b = new Binding([props: props, log: new StubLog(), SampleResult: sr, Parameters: cmd])
    new GroovyShell(this.class.classLoader, b).evaluate(script)
    return sr
}

List<StubSample> samples = []
def init = call('init')
println "INIT   ok=${init.ok} stop=${init.stop} label='${init.label}'"
if (!init.ok) { println init.data; System.exit(3) }
int guard = 0
while (props.getProperty('ts.more') == 'true' && guard++ < 200) {
    def s = call('step')
    samples << s
    println String.format('STEP   %-4s %-52s code=%-4s %s', s.ok ? 'OK' : 'FAIL', s.label, s.code, s.ok ? '' : s.msg)
}
def rep = call('report')
println "REPORT ok=${rep.ok}"
println rep.data

// ---------------------------------------------------------------- expectations for the Demo fixture (env t)
Map<String, Boolean> expected = [
    'TC1 Basics / a / ListItems': true, 'TC1 Basics / a / Create': true, 'TC1 Basics / a / Gql': true, 'TC1 Basics / a / UseFirst': true, 'TC1 Basics / a / Fail500': true,
    'TC1 Basics / b / ListItems': true, 'TC1 Basics / b / Create': true, 'TC1 Basics / b / Gql': true, 'TC1 Basics / b / UseFirst': true, 'TC1 Basics / b / Fail500': true,
    'TC2 FileAndScript / 1 / WriteIt': true, 'TC2 FileAndScript / 1 / ReadIt': true, 'TC2 FileAndScript / 1 / Calc': true,
    'TC2 FileAndScript / 2 / WriteIt': true, 'TC2 FileAndScript / 2 / ReadIt': true, 'TC2 FileAndScript / 2 / Calc': true,
    'TC3 StopOnFailure / x / A': false,
    'TC4 Timeout / y / Slow': false, 'TC4 Timeout / y / NextAfterSlow': true,
]
List<String> problems = []
expected.each { label, ok ->
    def s = samples.find { it.label == label }
    if (s == null) problems << "missing sample: ${label}"
    else if (s.ok != ok) problems << "${label}: expected ${ok ? 'pass' : 'fail'} but got ${s.ok ? 'pass' : 'fail'} (${s.msg})"
}
samples.findAll { !expected.containsKey(it.label) }.each { problems << "unexpected sample: ${it.label}" }
if (!samples.find { it.label.endsWith('/ A') }?.msg?.contains("expected eq 'wrong'")) problems << 'the failing check message of step A is not what was expected'
if (!samples.find { it.label.endsWith('/ Slow') }?.msg?.contains('timed out')) problems << 'the Slow step did not report a timeout'
if (!samples.find { it.label.endsWith('a / ListItems') }?.msg?.contains('known bug')) problems << 'the known-bug tag did not turn the failed check into a known bug'
def create = samples.find { it.label.endsWith('a / Create') }
if (create?.samplerData?.contains('Bearer abc')) problems << 'the Authorization header was not masked in the sampler data'
if (!create?.data?.contains('"x-test": "Oslo"')) problems << 'the header X-Test: _city_ did not reach the server resolved'
File hist = new File(root, 'Suites/Demo/History')
int histCount = 0
hist.eachFileRecurse(groovy.io.FileType.FILES) { if (it.name.endsWith('.xlsx')) histCount++ }
if (histCount != 6) problems << "expected 6 history files, found ${histCount}"
println()
if (problems) { println "PROBLEMS (${problems.size()}):"; problems.each { println ' - ' + it }; System.exit(1) }
println "ALL ${expected.size()} EXPECTATIONS HELD, ${histCount} history files written"
