/*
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
    List<JComboBox> combos = comps.findAll { it instanceof JComboBox }
    println "DRIVER: environment items = ${(0..<combos[0].itemCount).collect { combos[0].getItemAt(it) }}, selected ${combos[0].selectedItem}"
    println "DRIVER: instance items    = ${(0..<combos[1].itemCount).collect { combos[1].getItemAt(it) }}, selected ${combos[1].selectedItem}"
    println "DRIVER: tick boxes        = ${comps.findAll { it instanceof JCheckBox }.collect { it.text + (it.selected ? ' [x]' : ' [ ]') }}"
    def btn = { String n -> comps.find { it instanceof JButton && it.name == n } as JButton }
    if (mode == 'cancel') { onEdt { btn('cancel').doClick() }; return }
    onEdt { combos[0].setSelectedItem('pt') }
    onEdt { comps.findAll { it instanceof JCheckBox && (it.text.startsWith('3 ') || it.text.startsWith('4 ')) }.each { it.doClick() } }
    onEdt { comps.find { it instanceof JCheckBox && it.text.startsWith('b ') }.doClick() }
    onEdt { btn('validate').doClick() }
    Thread.sleep(300)
    println "DRIVER: status after Validate = ${comps.findAll { it instanceof JLabel && it.text?.startsWith('<html>') }.collect { it.text.replaceAll('<[^>]+>', ' ').trim() }}"
    onEdt { btn('run').doClick() }
}

Properties props = new Properties()
props.setProperty('ts.gui', 'true')
props.setProperty('ts.root', root.path)
props.setProperty('ts.home', home.path)
StubSample sr = new StubSample()
new GroovyShell(this.class.classLoader, new Binding([props: props, log: new StubLog(), SampleResult: sr, Parameters: 'init'])).evaluate(new File(home, 'TsRunner.groovy'))
driver.join()
println "INIT   ok=${sr.ok} stop=${sr.stop} label='${sr.label}'"
println sr.data.readLines().take(4).join('\n')
def st = props.get('ts.state')
if (st) println "QUEUE  env=${st.env} rows=${st.queue.collect { "tc${it.tc}/${it.dataId}" }}"
println new File(home, 'ts-last-selection.properties').exists() ? "LAST   ${new File(home, 'ts-last-selection.properties').readLines().findAll { !it.startsWith('#') }}" : 'LAST   (not written)'
