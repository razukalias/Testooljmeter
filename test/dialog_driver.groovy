// TEST ONLY - a JSR223 sampler script that starts a thread which clicks through the TsRunner window. Parameters: run | cancel
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.SwingUtilities

String mode = (Parameters ?: 'run').trim()
Thread.start {
    def all
    all = { Component c -> def out = [c]; if (c instanceof Container) c.components.each { out.addAll(all(it)) }; out }
    def onEdt = { Closure c -> SwingUtilities.invokeAndWait({ c() } as Runnable) }
    JDialog dlg = null
    for (int i = 0; i < 200 && dlg == null; i++) {
        Thread.sleep(100)
        dlg = Window.windows.find { it instanceof JDialog && it.visible && it.title.startsWith('TsRunner') } as JDialog
    }
    if (dlg == null) { System.err.println('DRIVER: window never appeared'); return }
    Thread.sleep(700)
    def comps = all(dlg)
    def btn = { String n -> comps.find { it instanceof JButton && it.name == n } }
    System.err.println("DRIVER: window is up, mode=${mode}")
    if (mode == 'cancel') { onEdt { btn('cancel').doClick() }; return }
    def combos = comps.findAll { it instanceof JComboBox }
    onEdt { combos[0].setSelectedItem('pt') }
    onEdt { comps.findAll { it instanceof JCheckBox && (it.text.startsWith('3 ') || it.text.startsWith('4 ')) }.each { it.doClick() } }
    onEdt { comps.find { it instanceof JCheckBox && it.text.startsWith('b ') }.doClick() }
    onEdt { btn('run').doClick() }
}
return null
