#!/usr/bin/env bash
# Developer test run (Linux / WSL / Git Bash). Needs: python3 + openpyxl, java, and a lib folder with groovy + POI jars
# (JMeter's own lib folder after setup-libs.ps1 is fine).
#
#   LIBDIR=/path/to/apache-jmeter-5.6.3/lib  JMETER=/path/to/apache-jmeter-5.6.3/bin/jmeter  test/run-tests.sh
#
# 1. a local mock server and a sample instance (test/fixture)
# 2. harness.groovy   runs init / step / report against it and checks 19 expectations
# 3. dialog_test.groovy  drives the selection window (only when xvfb-run or a display is there)
# 4. the real TsRunner.jmx in non-GUI JMeter (only when JMETER is set)
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
LIBDIR="${LIBDIR:?set LIBDIR to a folder with the groovy and poi jars}"
INST="$HERE/test/fixture/Suites/Demo"
clean() { rm -rf "$INST/History" "$INST/Logs" "$INST/Results" "$INST"/Files/*.txt "$HERE/ts-last-selection.properties"; }

python3 "$HERE/test/make_fixture.py"
python3 "$HERE/test/mock_server.py" 8099 & MOCK=$!
trap 'kill $MOCK 2>/dev/null || true' EXIT
sleep 1

echo "== harness"; clean
java -Dts.test.home="$HERE" -cp "$LIBDIR/*" groovy.ui.GroovyMain "$HERE/test/harness.groovy" t 2>&1 | grep -E "^(PROBLEMS| - |ALL )"

if command -v xvfb-run >/dev/null 2>&1 || [ -n "${DISPLAY:-}" ]; then
  RUN=""; command -v xvfb-run >/dev/null 2>&1 && RUN="xvfb-run -a"
  echo "== selection window (run)";    clean; $RUN java -Dts.test.home="$HERE" -cp "$LIBDIR/*" groovy.ui.GroovyMain "$HERE/test/dialog_test.groovy" run    2>&1 | grep -E "^(QUEUE|INIT|DRIVER: status)"
  echo "== config tab (edit, add, delete, save, open buttons)"; clean; python3 "$HERE/test/make_fixture.py" >/dev/null; $RUN java -Dts.test.home="$HERE" -cp "$LIBDIR/*" groovy.ui.GroovyMain "$HERE/test/dialog_config_test.groovy" 2>&1 | grep -E "^DRIVER: (config rows|after|rows now|will delete)"
  rm -f "$INST"/*.backup.*; python3 "$HERE/test/make_fixture.py" >/dev/null
  echo "== selection window (cancel)"; clean; $RUN java -Dts.test.home="$HERE" -cp "$LIBDIR/*" groovy.ui.GroovyMain "$HERE/test/dialog_test.groovy" cancel 2>&1 | grep -E "^INIT"
fi

if [ -n "${JMETER:-}" ]; then
  echo "== TsRunner.jmx in JMeter (non-GUI)"; clean
  "$JMETER" -n -t "$HERE/TsRunner.jmx" -l /tmp/tsrunner.jtl -j /tmp/tsrunner-jmeter.log -Jts.gui=false \
    -Jts.root="$HERE/test/fixture" -Jts.instance=Demo -Jts.env=t 2>&1 | grep -E "summary =|end of run"
  echo "history files: $(find "$INST/History" -name "*.xlsx" | wc -l) (expected 6)"
fi
clean
