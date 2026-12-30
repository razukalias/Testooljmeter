# JMeter runner for the TsTesttool workbooks

Runs the same instance workbooks, templates and `appsettings.json` as TsTesttool-cluad, but inside Apache JMeter, with **Groovy instead of C#**.
One thread, strictly sequential: testcases in workbook order, rows in sheet order, steps in sheet order.

All logic is one script, `TsRunner.groovy`. `TsRunner.jmx` only calls it three times (init, step, report), so every workbook step shows up in
JMeter as its own sample, with its own name, status code and time (View Results Tree, Aggregate Report, `.jtl`, HTML dashboard).

## Install

1. **JMeter 5.6.x on Java 8 up to 21.** (Tested on Java 8 and 21. Java 22 and newer do not work with the Groovy 3 that JMeter 5.6 ships.) HTTP is sent with the Apache HttpClient that comes with JMeter, so nothing extra is needed.
2. **Add Apache POI to JMeter's `lib` folder** (it reads and writes the Excel files):
   `.\setup-libs.ps1 -JMeterHome C:\apache-jmeter-5.6.3` and restart JMeter. The script skips jars that are already there.
   Manual alternative: put these from Maven Central into `lib`: `poi`, `poi-ooxml`, `poi-ooxml-lite` (5.2.5), `xmlbeans` (5.2.0),
   `commons-compress` (1.26.0), `SparseBitSet` (1.3), `curvesapi` (1.08).
3. **If the Java on the machine is too new (22 or later) or you cannot change it:** unzip any JDK 8 to 21 into a folder (a portable `.zip`, nothing is installed), set
   `JAVA_HOME` at the top of `start-jmeter.cmd` and start JMeter with that file. It only affects the window it starts.
4. Keep `TsRunner.jmx` and `TsRunner.groovy` together in one folder. The plan loads the script from **its own folder**, so JMeter can be
   started from anywhere and nothing has to be copied into JMeter's `bin`. (To use another script file: `-Jts.script=<full path>`.)

## Run in the GUI

Open `TsRunner.jmx`, press Start. A window opens:

- **Folder**: the TsTesttool folder (the one with `appsettings.json` and `Suites\`). It is found automatically when it is next to, or above, the
  folder of this plan (or is the `example` folder of this repo); otherwise Browse.
- **Environment**: the names under `Environments` in `appsettings.json` (`u`, `t`, `pt` if there are none). One per run.
- **Instance**: every folder in `Suites\` that has a workbook.
- **Testcases** and **Rows**: everything in the workbook; untick what you do not want. A row is only used when its testcase is ticked.
- **Config tab**: the `config` sheet of the chosen suite as an editable table (double-click a cell). Yellow cells are unsaved changes. **Save to workbook** writes only the changed cells, adds new steps at the end, removes deleted ones, and first makes a copy `workbook.backup.<time>.xlsx`. Close the workbook in Excel before saving. **Run** offers to save unsaved changes first.
- **Open** buttons: the workbook (in Excel), the latest history file, log and summary, the history folder and the suite folder.
- **Validate** checks the workbook, templates and response rows. **Run** validates first and does not start a broken run. **Cancel** stops the test.

The last choice is remembered in `ts-last-selection.properties` next to the plan.

## Run without a window (command line, pipelines)

```
jmeter -n -t TsRunner.jmx -l results.jtl -Jts.root=C:\TsTesttool-cluad -Jts.instance=MyInstance -Jts.env=t -Jts.testcases=1,3-5 -Jts.rows=*
```

| Property | Meaning |
|---|---|
| `ts.root` | TsTesttool folder (optional if it is found automatically) |
| `ts.instance` | instance name (optional when there is only one) |
| `ts.env` | environment name, required |
| `ts.testcases` | `*` (default), `2`, or `1,3-5` |
| `ts.rows` | `*` (default) or data ids, e.g. `a,b` (applied to every selected testcase) |
| `ts.gui` | `false` forces the properties even when JMeter has a screen |
| `ts.insecure` | `true` accepts any HTTPS certificate (test environments) |

## Try it without your own data: the example and the mock server

`example\` is a ready TsTesttool folder with one instance, **HttpVerbs**, and `mockserver\TsMockServer.exe` is a small local server for it.

1. Start `mockserver\TsMockServer.exe` (double-click; a window shows every request; close it to stop). It listens on `http://127.0.0.1:8099`.
   Another port: `TsMockServer.exe 9000` (then change `BaseUrl` in `example\appsettings.json`).
2. Open `TsRunner.jmx` in JMeter and press Start. The window already points at `example\`. Pick instance **HttpVerbs**, any environment, **Run**.
   Or: `jmeter -n -t TsRunner.jmx -l results.jtl -Jts.instance=HttpVerbs -Jts.env=t`

The workbook has 6 testcases (40 samples in total, all expected to pass):

| Testcase | Verbs and features |
|---|---|
| 1 CRUD flow (2 rows) | POST create, GET, PUT, PATCH, DELETE, then GET gives 404. The new id is carried on with `<From_response_Create.id_r>` |
| 2 Read variants | GET with a query string, HEAD, OPTIONS, a custom request header, a custom verb (PURGE), `{env}` in a URL |
| 3 Login and token | POST login, then GET with `Bearer <From_response_Login.token_r>`; without the token it must answer 401 |
| 4 Status and body types | status codes 404, 418, 503 as expected results, a form body, a 300 ms delay |
| 5 GraphQL and CaseQL (2 rows) | the template becomes the GraphQL body; a CaseQL step with typed variables |
| 6 File and script (2 rows) | File write and read, a Groovy step |

The mock server's routes are listed at the top of `mockserver\main.go`. `POST /api/reset` puts its items back.
Rebuild the exe with Go: `cd mockserver && set GOOS=windows && go build -ldflags="-s -w" -o TsMockServer.exe .`
Rebuild the workbook: `python tools/make_example.py` (needs `pip install openpyxl`).

## HTTPS certificates and Windows login (real systems)

- **"PKIX path building failed ... unable to find valid certification path"**: Java does not trust the site's certificate (typically a company CA that Windows knows but Java does not).
  This is not a login problem. Either
  - let Java use the Windows certificate store: in `start-jmeter.cmd` remove the `rem` before the `JVM_ARGS` line (it sets `-Djavax.net.ssl.trustStore=NONE -Djavax.net.ssl.trustStoreType=Windows-ROOT`), or
  - for test environments only: set `ts.insecure=true` (in `bin\user.properties`, or `-Jts.insecure=true`). Any certificate is accepted then.
- **Windows integrated authentication** (the site answers `401` with Negotiate or NTLM): the runner uses the logged-on Windows user when `httpclient-win` and JNA are in JMeter's `lib`
  (`setup-libs.ps1` downloads them; JNA must be version 4.5.2, newer 5.x versions fail with `NoSuchMethodError ... Sspi$SecBufferDesc`) and it runs on 64-bit Java on Windows. The log says at the start whether it is on:
  `Windows integrated authentication is on/off`. Switch it off with `ts.winauth=false`. Not tested against a real Windows domain by the author.

## How the workbook is read (checked against a real DataEngine workbook and the original tool's logs)

- **Request columns and `_name_`.** A column `createcase.serie` is the variable `_serie_` **in the step `createcase` only**. A column without a prefix (`Keyflow`, `corrilationid`, `Description`) is visible in every step.
  `<From_request_MM.filnamn_r>` reads the column `MM.filnamn` (or, inside the step `MM`, `<From_request_filnamn_r>`).
- **Dynamic values** in any request cell, URL, template or expected value: `<guid>`, `<randomnumber>` (6 digits), `<randomnumber_8>` (8 digits), `<datum>` (`yyyy-MM-dd`) and `<datum:format>` with .NET formats.
  Careful, as in the original: `mm` is minutes and `MM` is the month, so `yyyymmdd` gives year + minutes + day. A request cell gets its value once per row, so `<From_request_...>` returns exactly what was sent.
- **Config sheet:** `header_<Name>` columns (`header_Accept`, `header_X-Correlation-Id`) become request headers (placeholders allowed, blank = not sent), JSON members whose value is empty after replacement (empty strings, `null`, `{}`; `[]` stays) are always left out of a request body, like in the original (the `ignoreempty` column is not used for that), `expectedstatus` (`200`, or `200,201`) is the status that counts as success, `assert=false` skips the response checks of the step, `wait` is in **milliseconds**, `contenttype` accepts `json`, `xml`, `text`, `form`.
- **Request sheet:** `dontrun` holds the step names that are not run for that row (`true`, `all` or `*` = no step).
- **`ignoreempty` (config sheet)** is about the response sheet: `true` or blank = a blank expected cell is not checked, `false` = a blank expected cell means the value must be empty (`{empty}`). (Assumption: the original's logs only show `true`.)
- **Response sheet:** `{eq}`, `{ne}`, `{contains}`, `{empty}`, `{notempty}`, ... and alternatives such as `{eq|empty}`. `true` and `True` are the same. `step.statusCode` is the HTTP status.
- **CaseQL steps:** the response is changed like in the original tool: `forms:[{fields:[{name,value}]}]` becomes `forms:{name:"value"}`, so a check on `step.data.cases[0].forms.registreringsnummer` works (the history file and the log show the changed response).
- **`<runscript(...)>`** in any cell: `<runscript(code)>` runs Groovy code; `<runscript(template:bfs.groovy, bfs:<From_request_createcase.bfsarendenummer_r>)>` runs the script file from `Templates\` with the named values
  (`Runtime.Get("bfs")` or `TS.Get("bfs")`, or just the variable `bfs`). The result of the script (`return ...`) replaces the tag. A `.csx` name is looked up as `.groovy`; the script itself must be Groovy, not C#.
- Not done: running the rows in parallel (this runner is sequential on purpose), `assertonlyresponse`, SQL, Browser and ActionManual steps.

## Where the results are

In the suite folder: `History\<env>\passed\` and `History\<env>\failed\` (one `.xlsx` per row, by the result of the row: Config, Request, Response, Assertions, ResolvedValues), `Logs\<run>.log`, `Results\<run>-summary.txt`.
Each history file's path is written to the JMeter log as it is created, and all of them are listed in the `TsRunner report` sample at the end.

## What the runner does

- **Steps**: HTTP, GraphQL, CaseQL (sent like GraphQL), File, Script (Groovy). SQL, Browser, ActionManual and the like fail with a clear message (and a warning at validation).
- **HTTP**: `targeturl` (a path starting with `/` gets the environment's `BaseUrl`), `verb`, `contenttype`, the template as the body, `wait` (ms) before the step.
  `stepconfig` JSON: `headers` (object), `timeout` (seconds, default 60). A timeout fails the step and the run goes on with the next one.
- **`{env}`** in a `targeturl` (or anywhere in a step) becomes the selected environment, e.g. `https://api-{env}.example.com/x` gives `api-pt.example.com`.
  `{BaseUrl}` or any other setting of the environment in `appsettings.json` works the same way.
- **GraphQL / CaseQL**: the query is the template, or `inline`/`query`/`queryfile` in `stepconfig`. In `variables`, a value that is only `"_*column*_"` keeps its type (a number stays a number).
  The template is the query; the body becomes `{"query": ..., "variables": ..., "operationName": ...}` from `stepconfig` (`variables`, `operationName`).
- **File** (`stepconfig`): `action` = write, append, read, exists, delete, mkdir, copy, move; `path`, `target`. Paths are relative to the instance folder.
- **Script**: Groovy from `stepconfig` `inline` or the template. `_column_` and `TS.Text("column")` read a request column; `vars`, `responses`, `env` are available.
  A C#-style `Runtime.Text("x")` is rewritten. Code that is still C# fails with "not valid Groovy".
- **Placeholders** in templates, URLs, header values and expected values: `_column_` (request columns, `env`, the environment's other settings),
  `<From_response_Step.path_r>` (earlier response of this row), `<From_request_column_4>` (request sheet, row 4), `<runscript(groovy)>`.
- **Response sheet**: a column named `{verb}Step.path` is checked after `Step` runs. Paths: `statusCode`, `body`, `output`, `elapsedMs`, `headers.Name`, or a JSON path
  such as `items[0].name`. Verbs: `eq` (default), `ne`, `contains`, `notcontains`, `startswith`, `endswith`, `regex`, `notregex`, `lt`, `le`, `gt`, `ge`, `empty`,
  `notempty`, `exists`, `notexists`. A cell can carry its own verb (`{contains}Welcome`) and a known-bug tag: `value <bug: t; reason>` (environments `t`, or `*`)
  turns a failed check into a *known bug*, which counts as a pass.
- `stoponfailure` (config column or `stepconfig`) ends the row after a failed step. `enabled` = False skips a step.

## Assumptions to confirm against your real workbooks

I could not read the C# source when this was written. The sheet and column names come from the editor and history code of TsTesttool-cluad as it appeared
in the earlier chat. These are the points that were not confirmed; each is a small, isolated change in `TsRunner.groovy`:

1. `extractvariable` (response sheet) is read as lines `name=Step.path`. The real format may differ.
2. The suffix of `<From_..._x>` is read as: digits = absolute row of the request sheet, a single letter = this row.
3. A step answering HTTP 400 or above fails unless the response sheet has a `statusCode` check for it. `eq` compares text exactly (numbers numerically).
4. File step actions and their `stepconfig` keys, and the `stepconfig` keys for headers and timeout, follow the names above.
5. The history workbook has the same sheet names and the same columns as the app's Config, Request and ResolvedValues sheets as far as they were visible; the Response sheet and
   the added Assertions sheet are this runner's own layout.
6. Not supported: iterations, stages (Setup/Test/Teardown scheduling), multipart bodies, parallel rows, the C# scripts themselves.
7. Every row gets its own cookie jar and connection (rows are independent).

If a workbook does not match, press **Validate** first: it reports what it cannot read.

## Tests

`test/run-tests.sh` (Linux, WSL or Git Bash; see the file for the environment variables) builds a sample instance and a local mock server, then
runs the script step by step, drives the selection window, and runs `TsRunner.jmx` in non-GUI JMeter. At the time of writing all of it passed on JMeter 5.6.3 (Groovy 3.0.20), Java 21.
