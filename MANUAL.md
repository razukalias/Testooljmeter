# TsRunner for JMeter: user manual

Dec 28, 2026 · @Alias-78

## What it is and how it works

TsRunner runs the same Excel workbooks, templates and `appsettings.json` as the original TsTesttool (DataEngine), but inside Apache JMeter and with Groovy instead of C#. It runs on one thread, strictly in order: testcases in workbook order, data rows in sheet order, steps in sheet order.

All logic is in one script, `TsRunner.groovy`. The plan `TsRunner.jmx` only calls that script three times, so every workbook step appears in JMeter as its own sample, with its own name, status code and time.

1. **Init** (setUp thread group): reads the workbook, opens the selection window (or reads `-J` properties), validates, and builds the queue of rows.
2. **Step** (a While controller that repeats while `ts.more` is true): runs the next step of the next row, and returns one sample.
3. **Report** (tearDown thread group): writes the summary and lists the history files.

Supported step types are HTTP, GraphQL, CaseQL, File and Script. A sample is named `TC<testcase index> <testcase name> / <data id> / <step name>`, so View Results Tree, the Aggregate Report, the `.jtl` file and the HTML dashboard all show your workbook’s own names.

## Installation and first run

You need Apache JMeter 5.6.x on Java 8 up to 21. Java 22 and newer do not work, because the Groovy 3 that ships with JMeter 5.6 cannot read their class files (the log then says “Unsupported class file major version”). Nothing else has to be installed for HTTP: requests go out through the Apache HttpClient that is already in JMeter’s `lib` folder, which is why Java 8 works.

1. **Download the repo** (`razukalias/Testooljmeter`) and keep `TsRunner.jmx`, `TsRunner.groovy`, `setup-libs.ps1` and `start-jmeter.cmd` together in one folder. The plan loads the script from its own folder, so you can start JMeter from anywhere. To use another script file, set `-Jts.script=<full path>`.
2. **Add the libraries.** Run `.\setup-libs.ps1 -JMeterHome "C:\Program Files (x86)\Apache\Apache Jmeter 5.6.3"` (use your own JMeter folder) and restart JMeter. It downloads Apache POI (reads and writes the Excel files) and, for Windows login, `httpclient-win` 4.5.14 with JNA 4.5.2.
3. **Remove clashing versions.** If `lib` already holds another version of one of these jars, the script moves the old one to `<JMeterHome>\lib-old-versions`. A leftover `commons-compress-1.21.jar` is the usual cause of the error `NoSuchMethodError ... ZipArchiveInputStream.getNextEntry`.
4. **Start JMeter on a suitable Java.** If the machine’s Java is 22 or newer, or has no `JAVA_HOME`, unzip any JDK 8 to 21 into a folder (a portable zip is enough), edit the two `set` lines at the top of `start-jmeter.cmd` (`JAVA_HOME` and `JMETER_HOME`) and start JMeter with that file. It only affects the window it opens.
5. **Open `TsRunner.jmx`** and press Start. The first run can use the `example` folder and the local mock server (see the last section of this manual for what to expect).

Manual alternative for step 2: copy these jars from Maven Central into JMeter’s `lib` folder: `poi`, `poi-ooxml`, `poi-ooxml-lite` (5.2.5), `xmlbeans` (5.2.0), `commons-compress` (1.26.0), `SparseBitSet` (1.3), `curvesapi` (1.08), and for Windows login `httpclient-win` (4.5.14), `jna` and `jna-platform` (4.5.2). JNA must be 4.5.2: newer 5.x versions fail with `NoSuchMethodError ... Sspi$SecBufferDesc`.

## Folder layout and appsettings.json

The runner works on a TsTesttool folder (the “root”): the folder that has a `Suites` subfolder and, usually, an `appsettings.json`. One suite is one subfolder of `Suites`. The old folder name `Instances` still works, but `Suites` is used first.

```
<root>\
  appsettings.json
  Suites\
    MySuite\
      workbook.xlsx      the workbook (config, request, response sheets)
      Templates\           request bodies, GraphQL queries, scripts
      Files\               optional, for File steps
      History\<env>\passed, History\<env>\failed     created by the runner
      Logs\  Results\                                  created by the runner
```

**Finding the root.** With `-Jts.root=<folder>` or the Folder field of the selection window it is exactly that folder. Otherwise the runner looks in the folder of `TsRunner.jmx`, in its parent folders (up to five levels), in a `TsTesttool-cluad` folder next to them and in an `example` folder.

**Finding the workbook.** In a suite folder the runner uses `workbook.xlsx`. If there is none, it uses a file named like the folder (`<suite name>.xlsx`), and after that the first `.xlsx` in alphabetical order. Files starting with `~$` (Excel lock files) and files with `.backup.` in the name are ignored. The workbook is read from a copy, so it can stay open in Excel (saving from the Config tab needs it closed).

**Finding a template.** The `templetsource` cell is looked up in the suite folder, then in its `Templates` folder, then in the root. A full path also works.

**appsettings.json.** The runner reads two things from it:

| Key | Meaning |
| --- | --- |
| `Environments` | A list of objects (`{"Name": "t", "BaseUrl": "https://..."}`), a list of names, or an object with one entry per environment. These names fill the Environment drop-down. If the file or the key is missing, the names are `u`, `t` and `pt`. |
| Other settings of an environment | Every plain value of the chosen environment becomes a variable for that run. `BaseUrl` is used for relative `targeturl` cells. A nested `Variables` object adds its members as variables too. |

The other settings of the original appsettings file (timeouts, folder names, `MaskSensitiveData` and so on) are not needed: the runner keeps its own defaults (60 seconds request timeout per step, changed per step in the workbook) and uses the fixed folder names above. Secrets in headers and bodies (passwords, tokens, authorization) are masked in the history files.

## The workbook: config, request and response sheets

Every workbook has three sheets, named `config`, `request` and `response`. Header names are not case sensitive, and the first row of each sheet is the header row. A blank cell in the `testcaseindex` column means “same testcase as the row above”.

### config: the steps

One row is one step. The rows of a testcase run in sheet order.

| Column | Meaning |
| --- | --- |
| `testcaseindex`, `testcase` | Number and name of the testcase. Fill them on the first row of the testcase only. |
| `stepname` | Name of the step, unique inside its testcase. It names the JMeter sample and is how checks and `<From_response_...>` refer to the step. |
| `steptype` | `HTTP`, `GraphQL`, `CaseQL`, `File` or `Script` (`Groovy` is the same as Script). SQL, Browser, ActionManual, WCF and SOAP steps are not supported: if enabled, they fail with a clear message. |
| `enabled` | `false`, `0` or `no` skips the step. Blank means on. |
| `templetsource` | Template file (the spelling is the original’s). Request body, GraphQL query or script. |
| `targeturl` | A full URL, or a path starting with `/` that is added to the environment’s `BaseUrl`. `{env}` and other placeholders are allowed. |
| `verb` | `GET`, `POST`, `PUT`, `PATCH`, `DELETE`, `HEAD`, `OPTIONS` or any other word (for example `PURGE`). Blank: `POST` when the step has a body, otherwise `GET`. GraphQL and CaseQL are always `POST`. |
| `contenttype` | `json`, `xml`, `text`, `form` or a full media type. Blank with a body: `application/json`. |
| `wait` | Milliseconds to wait before the step. |
| `timeout` | Seconds before the request is aborted. Blank: 60. |
| `expectedstatus` | The HTTP status that counts as success, for example `200` or `200,201`. Blank: any status below 400 passes. |
| `stoponfailure` | `true`: if this step fails, the remaining steps of that row are not run. |
| `assert` | `false` skips the response checks of this step. Blank or `true`: the checks run. |
| `ignoreempty` | About the response sheet: blank or `true` means a blank expected cell is not checked, `false` means it must be empty. It does not affect the request body. |
| `header_<Name>` | One column per request header, for example `header_Accept` or `header_X-Correlation-Id`. The cell is the value and may use placeholders. A blank cell means the header is not sent. |
| `stepconfig` | Extra settings as a JSON object, see below. |

The columns `assertonlyresponse` and `manualtimeoutminutes` of the original are read but have no effect.

`stepconfig` accepts these keys (all optional):

| Key | Meaning |
| --- | --- |
| `headers` | An object with header names and values. |
| `contentType` | Same as the `contenttype` column. |
| `timeout` or `timeoutSeconds` | Seconds, same as the `timeout` column. |
| `stopOnFailure` | `true` or `false`. |
| `operationName`, `variables` | For GraphQL and CaseQL, see the step types section. |
| `inline`, `query`, `queryfile` | The query or script text, or a file name, when there is no template. |

### request: the data rows

One row is one data row (one run of all the steps of the testcase). `testcaseindex` and `dataid` are required. The `dataid` (for example `row01`) is unique inside a testcase and is what you pick in the selection window. A row with nothing in `dataid` is ignored.

`dontrun` holds the names of the steps that are not run for this row, separated by comma or space. `true`, `all` or `*` skips every step of the row.

All other columns are variables for the templates, URLs and headers. How they are named and used is described in the next section.

### response: the expected values

Each data row needs a row in the response sheet with the same `testcaseindex` and `dataid`. Every other column is a check on one value of one step. Section “Response checks” explains the column names and the operators.

### Validation

Before a run, and with the Validate button, the runner reports as errors: a testcase with no steps, a step name used twice in a testcase, a `dataid` used twice, a data row without a response row, a broken `stepconfig`, and a template file that cannot be found. It reports as warnings: unsupported or unknown step types, a step without `targeturl`, and response columns that name a step that does not exist.

## Placeholders and dynamic values

Placeholders can be used in templates, URLs, `header_` cells, `stepconfig`, GraphQL variables, scripts, request cells and the expected values of the response sheet. They are replaced just before a step is sent.

### Variables from the request sheet: `_name_`

A request column is a variable. How its name works depends on the column header:

| Column header | Variable name | Visible in |
| --- | --- | --- |
| `Keyflow` (no dot) | `_Keyflow_` | every step of the row |
| `createcase.serie` | `_serie_` | only the step `createcase` |
| `MM.filnamn` | `_filnamn_` | only the step `MM` |

Two steps can therefore use the same variable name with different values (`mm.name` and `createcase.name` are both `_name_` in their own step). Names are not case sensitive and may contain letters such as å, ä and ö. The columns `testcaseindex`, `testcase`, `dataid` and `dontrun` are not variables; `Description` is.

The environment adds more variables: every plain value of the chosen environment in `appsettings.json` (for example `BaseUrl`), plus `env` and `environment`, which hold the environment name (`u`, `t` or `pt`).

A request cell is resolved once per row, and its text is trimmed. That means a cell with `<guid>` or `<randomnumber>` has one value for the whole row, and `<From_request_MM.filnamn_r>` returns exactly the file name that was sent. If a `_name_` matches no variable, it stays in the text as it is and the log shows a warning that names the placeholders and lists the variables of that step.

Values are inserted as plain text. A value that contains a double quote or a line break would break a JSON body, so avoid them or build the body so that the value cannot do that.

### Environment in a URL: `{env}`

`{env}` and `{environment}` become the environment name, so `https://api-{env}.example.com/` becomes `https://api-pt.example.com/` when you run `pt`. `{BaseUrl}` or any other setting of the chosen environment works in the same way.

### Values from earlier steps and rows

| Placeholder | Result |
| --- | --- |
| `<From_response_Step.path_r>` | A value from the response of an earlier step of the same row, for example `<From_response_createcase.derivedDno_r>`. The path is described in the section Response checks. It is an error if the step has not run yet or the path does not exist. |
| `<From_request_Column_r>` | The resolved value of a request cell of the same row. Use the full header (`MM.filnamn`), or just the short name inside the same step. |
| `<From_request_Column_3>` | The raw text of that column in sheet row 3 (the row number as Excel shows it). |

The closing `_r` ends the name. Without it the name would not be recognized when it ends with a digit.

### Generated values

| Placeholder | Result |
| --- | --- |
| `<guid>` | A new GUID, for example `9f21fad1-edfd-40e9-827a-1ae4b4ba6349`. |
| `<randomnumber>` | A random number with 6 digits. |
| `<randomnumber_8>` | A random number with 8 digits (any count works: `_5`, `_10`). |
| `<datum>` | Today’s date as `yyyy-MM-dd`. |
| `<datum:format>` | The current time in a .NET style format, for example `<datum:yyyyMMdd HH:mm:ss>`. |

Format letters: `yyyy` year, `MM` month (`MMM` abbreviated name), `dd` day, `HH` hour 00-23, `hh` hour 01-12, `mm` minutes, `ss` seconds, `fff` milliseconds, `tt` AM or PM. Careful: as in the original tool, **`mm` is minutes and `MM` is the month**. The format `yyyymmdd` gives year, then minutes, then day (for example `20265230`). Several letters in a row, like `mmm`, give the two-digit minutes.

### Typed variables: `_*name*_`

In the `variables` of a GraphQL or CaseQL step, a value that consists only of `"_*name*_"` keeps the type of the cell: `5` stays a number, `true` stays a boolean, and a JSON object stays an object. With `"_name_"` the value is always text.

### Scripts: `<runscript(...)>`

Runs Groovy code or a script file and puts its result in place. See the section Scripts in Groovy.

## Step types: HTTP, GraphQL, CaseQL, File, Script

### HTTP

Sends one request and keeps the response (status, headers, body) for checks and for later steps.

- **Body.** The template file, with its placeholders replaced. If the body is JSON, every member whose value is empty after replacement (empty text, `null`, `{}`) is removed and the JSON is re-formatted with two-space indentation, as the original tool does. Empty lists (`[]`) stay. Inside a list, an object that becomes empty is removed too, so `"counterparts": [ { "id": "" } ]` is sent as `"counterparts": []`. A value left out completely (`"isPrimary": _isPrimary_` with an empty cell) counts as empty. A body that is not JSON (form data, XML, plain text) is sent as written.
- **Verb and URL.** From the `verb` and `targeturl` columns. A path that starts with `/` is added to the environment's `BaseUrl`.
- **Headers.** From the `header_` columns and `stepconfig.headers`. A `Content-Type` is added from `contenttype` when the step has a body. `Content-Length` is never set by hand.
- **Cookies and redirects.** Each data row has its own cookie jar, so a login in the first step stays valid in the later steps of the same row. Redirects are followed (also for POST). Requests are not retried automatically.
- **Timeout.** 60 seconds unless the `timeout` column or `stepconfig` says otherwise. The step then fails with "timed out after N ms".
- **Success.** Without `expectedstatus`, any status below 400 passes. With `expectedstatus` (for example `404` or `200,201`), exactly those statuses pass and everything else fails. A response check on `statuscode` also counts as an explicit decision about the status.

### GraphQL and CaseQL

Both work in the same way: one POST with a JSON body `{"query": ..., "operationName": ..., "variables": ...}`.

- The **query** is the template (a `.graphql` file) with its placeholders replaced. If the template is already a JSON object that contains `"query"`, it is sent as it is. Without a template, use `stepconfig` with `inline`, `query` (the text) or `queryfile` (a file name).
- `stepconfig` can hold `operationName` and `variables`, for example `{"operationName":"getid","variables":{}}`. In `variables`, placeholders work, and `"_*name*_"` keeps numbers, booleans and objects typed.
- **CaseQL only:** in the response, `forms: [ { fields: [ {name, value}, ... ] } ]` is changed to `forms: { name: "value", ... }`. Values become text, `null` stays `null`, and other members of a form object are kept. Checks, the log and the history file all see the changed response, so a check on `flattenforms.data.cases[0].forms.registreringsnummer` works.

### File

Works with files on the machine that runs JMeter. A relative path starts in the suite folder. Set these in `stepconfig`:

| Key | Meaning |
| --- | --- |
| `action` | `write` (default), `append`, `read`, `exists`, `delete`, `mkdir`, `copy` or `move`. |
| `path` | The file or folder (or the `targeturl` cell). Placeholders work. |
| `content` | Text to write or append, when there is no template. The template, if any, is used first. |
| `target` | The destination of `copy` and `move`. |

The response of a File step is its result: the path for write, append, copy and move, the file text for `read`, and `true` or `false` for `exists`, `delete` and `mkdir`. Check it with the path `output` (or `body`).

### Script (Groovy)

Runs Groovy code from the template file or from `stepconfig.inline`. Inside the script you can use `Runtime.Get("x")`, `Runtime.Set("x", value)` and `Runtime.Text("x")` to read and set variables, `_x_` for a variable's text, `env` for the environment name, `vars` (all variables) and `responses` (the responses of earlier steps of the row), and `log`. What the script returns is the step's `output`, which later steps and checks can use. Details and examples are in the section Scripts in Groovy.

A variable set with `Runtime.Set` stays available for the later steps of that row.

## Response checks, known bugs and extracting values

### Column names

A column of the response sheet (except `testcaseindex`, `testcase`, `dataid` and `extractvariable`) is a check. Its header is `Step.path`, optionally with an operator in front:

| Header | Checks |
| --- | --- |
| `createcase.derivedDno` | the value `derivedDno` in the JSON response of the step `createcase` |
| `{notempty}createcase.caseid` | the same, with the operator `notempty` for the whole column |
| `flattenForms.data.cases[0].forms.registreringsnummer` | a value deep in the response, with a list index |
| `flattenforms.statusCode` | the HTTP status code of the step |

The step name is not case sensitive. The cell of a data row holds the **expected value**. Without an operator the check is `eq` (equal). A cell can have its own operator that replaces the header’s: `{contains}2030` or `{empty}`. Alternatives are written with `|`: `{eq|empty}` passes if the value is equal to the text or empty. Placeholders work in the cell, for example `<From_request_mm.Registrator_r>`, `<From_response_createcase.derivedDno_r>` or `{contains}<datum>`.

A blank cell is normally not checked (see `ignoreempty` in the config sheet). To check that a value is empty, write `{empty}`.

### Operators

| Operator | Passes when |
| --- | --- |
| `eq` (also `equals`, `is`, `=`) | the value equals the text |
| `ne` (also `neq`, `notequals`, `!=`) | it does not equal |
| `contains`, `notcontains` | the value includes the text, or does not |
| `startswith`, `endswith` | the value starts or ends with the text |
| `regex`, `notregex` | a regular expression finds a match, or none |
| `lt`, `le`, `gt`, `ge` (also `<`, `<=`, `>`, `>=`) | numeric or text comparison |
| `empty`, `notempty` | the value is empty (a missing value is empty), or not empty |
| `exists`, `notexists` | the path is in the response, or is not |

Comparison rules: when both sides are numbers, they are compared as numbers (`5` equals `5.0`). `true` and `false` are compared without regard to case, so `True` equals `true`. All other text is compared exactly, including upper and lower case.

### Paths

For JSON responses use dots and list indexes: `data.cases[0].documents[1].name`. A leading `$.` is allowed, and `['key']` is allowed for names with special characters. Names are matched exactly first, then without regard to case. These special paths work for every step:

| Path | Value |
| --- | --- |
| `statuscode` (or `status`) | the HTTP status code |
| `elapsedms` (or `responsetime`) | the time of the step in milliseconds |
| `body` (or `text`) | the whole response text |
| `output` | the result of a File or Script step |
| `headers.<name>` | a response header (the name in lower case) |

If the JSON itself has a field called `status`, `status` reads the HTTP code instead. Use `$.status` to read the JSON field.

### Known bugs

Write `<bug: pt,t; free text>` in an expected cell to mark a failure as a known bug in those environments. If the check fails in `pt` or `t`, its result is BUG instead of FAIL, the step is reported as “passed (known bug)”, and the summary counts it under known bugs. If it fails in another environment it still fails. `<bug: *; text>`, `<bug: all; text>` and `<bug: ; text>` apply to every environment. The rest of the cell, without the tag, is the expected value. A known bug that starts to pass is simply a pass.

### Taking values out of a response

To use a value in later steps without writing `<From_response_...>` each time, add a column `extractvariable` to the response sheet. Each line (separated by a new line or `;`) is `name=Step.path`, for example `caseid=createcase.caseid`. After the step has run, the variable `name` can be used as `_name_` in the later steps of the same row.

### How a step passes

All checks of a step are evaluated, even if one fails, and the history file lists each of them. A step fails when its request fails (connection error, timeout, an unwanted HTTP status, a script error) or when any check has the result FAIL. A failed step ends the row if `stoponfailure` is on; otherwise the next step still runs.

## Running: selection window and command line

### In the JMeter window (GUI)

Open `TsRunner.jmx` (or start JMeter with `start-jmeter.cmd`) and press Start. A selection window opens where you pick the TsTesttool folder (the one that contains `Suites`), the suite, the environment, the testcases and the data rows. Press Run to start. The last choice is saved in `ts-last-selection.properties` and is suggested the next time.

While the run is going, every step is one sample in the results tree, `named TC<number> <testcase name> / <dataid> / <step> (for example TC1 Create case / row01 / createcase)`. A failed step shows the reason in the response data: the request, the response and each check with its expected and real value.

### Config tab and Open buttons

The window has two tabs. **Run** holds the testcases and rows to tick. **Config** shows the `config` sheet of the chosen suite as a table, so a step can be changed without opening Excel.

- **Edit.** Double-click a cell and type. Cells with an unsaved change are yellow.
- **Add step / Delete step.** Add puts a new row (type HTTP) at the end of the sheet. Delete asks first. Both take effect when you save.
- **Save to workbook.** Writes only the changed cells into `workbook.xlsx`, adds new rows and removes deleted ones. Numbers stay numbers. Before each save a copy `workbook.backup.<time>.xlsx` is made in the suite folder. Close the workbook in Excel first, otherwise Windows refuses the write and the window says so.
- **Revert.** Reloads the sheet from the file and drops unsaved changes.
- **Run and suite change.** If there are unsaved changes, Run offers to save them first, and choosing another suite asks before they are discarded.

The Config tab edits the `config` sheet only. The `request` and `response` sheets are changed in Excel (use the Workbook button).

The **Open** row below the tabs works on the chosen suite and environment:

| Button | Opens |
| --- | --- |
| Workbook (Excel) | `workbook.xlsx` in the program Windows has for it |
| Latest history file | The newest file in `History/<env>/failed` or `passed` |
| Log | The newest file in `Logs` |
| Summary | The newest summary in `Results` |
| History folder | `History/<env>` (or `History`) in Explorer |
| Suite folder | The suite folder in Explorer |

If no run has produced a file yet, the window says so instead of opening anything.

### Without a window (command line)

When no window can be shown (JMeter started with `-n`, a build server, a headless machine), the selection comes from properties:

```
jmeter -n -t TsRunner.jmx -Jts.root=C:\TsTesttool -Jts.instance=DataEngine -Jts.env=t -Jts.testcases=1,3-5 -Jts.rows=row01,row04 -l result.jtl
```

| Property | Meaning |
| --- | --- |
| `ts.root` | The folder with `Suites` (and `appsettings.json`). If left out, the runner looks near the JMeter folder and the current folder. |
| `ts.instance` | The suite name (a folder in Suites). Optional if there is only one. |
| `ts.env` | The environment name. Required. |
| `ts.testcases` | Testcase numbers: `*` or `all` (default), a list `1,3`, a range `2-5`, or a mix. |
| `ts.rows` | `dataid` values (`row01,row04`), the same for each selected testcase. `*` (default) runs every row. |
| `ts.gui` | `false` forces the no-window mode and `true` forces the selection window. |
| `ts.insecure` | `true` accepts any HTTPS certificate. See the section on certificates. |
| `ts.winauth` | `false` turns Windows integrated login off. |
| `ts.script` | Path to `TsRunner.groovy` if you keep it somewhere else. |

On the command line a `-J` property needs the form `-Jname=value`. A path with spaces needs quotation marks around the whole argument.

### What happens in a run

1. **Init** (the `setUp` group): the workbook is read and checked, the log starts, and the list of rows to run is made. Errors in the workbook stop the run here, with the reason in the sample.
2. **Steps** (the loop): each pass runs one step of one row. The runner takes the rows one at a time in order, and the steps of a row in the order of the config sheet. A disabled step or a step named in `dontrun` is skipped and counted as not run.
3. **Report** (the `tearDown` group): the history files are closed, the summary is written, and the “TsRunner report” sample shows it.

Rows are run one after the other (see the section on differences). Do not raise the thread count in the JMeter plan: one thread is what the runner is built for.

## Results: history files, logs and summary

Everything is written inside the suite folder (`Suites/<suite>/`).

| Output | Where | Content |
| --- | --- | --- |
| History file per row | `History/<env>/passed/` or `History/<env>/failed/` | An Excel file with the row’s steps, the requests that were sent, the responses and every check with its expected and real value. A row goes to `passed` when all its steps passed (known bugs count as passed) and to `failed` otherwise. |
| Summary | `Results/<runId>-summary.txt` | The totals of the run and the list of history files. |
| Log | `Logs/<runId>.log` | Every message of the run, with the step names, warnings about unknown `_name_` placeholders, and errors. |
| JMeter samples | JMeter’s own results (the tree, or the `-l` file) | One sample per step with request, response and the check results. |

The history file is named `<suite>_<runId>_tc<number>_<dataid>_<env>.xlsx`. The `runId` is the start time of the run, so files of different runs never overwrite each other.

### Totals in the summary

- **Rows**: the number of data rows that were run, and how many of them had a failure.
- **Steps run**: steps that were sent or run.
- **passed**, **known bugs**, **failed**: the result of the steps that ran.
- **not run**: steps skipped because of `enabled`, `dontrun`, or `stoponfailure` after an earlier failure.

### Pass and fail in JMeter

A JMeter sample is green when the step passed (or is a known bug) and red when it failed. A skipped step is a green sample with `(skipped)` in its name, so it does not disturb the error percentage. The “TsRunner report” sample at the end is always green: it is a report, not a test.

## HTTPS certificates and Windows login

### Certificate error (PKIX path building failed)

Java does not use the Windows certificate store. If the API has an internal certificate, the first request fails with `PKIX path building failed`. This is not a login problem. Two fixes:

1. **Use the Windows store (recommended).** In `start-jmeter.cmd`, or in the environment, set `JVM_ARGS=-Djavax.net.ssl.trustStore=NONE -Djavax.net.ssl.trustStoreType=Windows-ROOT`. Java then trusts what Windows trusts.
2. **Accept every certificate (tests only).** Start with `-Jts.insecure=true`. The certificate and host name are then not checked at all.

### Windows integrated authentication

An API that uses your Windows login (Negotiate/NTLM/Kerberos) works when these three files are in JMeter’s `lib` folder: `httpclient-win-4.5.14.jar`, `jna-4.5.2.jar` and `jna-platform-4.5.2.jar`. `setup-libs.ps1` downloads them. The version of JNA matters: version 5 fails with `NoSuchMethodError ... Sspi$SecBufferDesc`, and `setup-libs.ps1` moves it away.

The log says at the start `Windows integrated authentication is on` or `is off`. The login is the one of the Windows user that runs JMeter. To turn it off (for an API that does not need it), use `-Jts.winauth=false`.

This was tested for the start-up and the library loading only. A login against a real domain has to be checked on your machine: if you get 401, check the user, the host name in the URL (Kerberos needs the real host name, not an IP address), and that the JMeter log has no error about `WinHttpClients`.

### Java 8

JMeter 5.6.3 runs on Java 8 to 21. Java 22 or later fails with “Unsupported class file major version”. The runner needs nothing newer than Java 8.

## Scripts in Groovy

The original tool runs C# scripts. JMeter cannot, so scripts are written in **Groovy**. Groovy is close to C# and Java, and most small scripts need only a few changes. Scripts can be used in two places: inside a request cell with `<runscript(...)>`, and as a whole step of the type Script.

### Inline: `<runscript(code)>`

The code is evaluated and its last value, as text, replaces the tag.

```
<runscript(new Date().format('yyyy') + '-' + Runtime.Get('serie'))>
```

### From a file: `<runscript(template:file, name:value, ...)>`

Runs a script file from the `Templates` folder. After `template:` come named values, separated by commas. Each value can contain placeholders, for example:

```
<runscript(template:bfs.groovy, bfs:<From_request_createcase.bfsarendenummer_r>)>
```

In the script, `Runtime.Get("bfs")` gives that value. Named values override variables with the same name. If you write `bfs.csx`, the runner looks for `bfs.groovy` and runs that instead. If only the C# file exists, you get an error that says to create the Groovy file. Everything the script needs must come in as a named value or be a variable of the step.

### What a script can use

| Name | Meaning |
| --- | --- |
| `Runtime.Get("x")` | The variable `x` (or the named value), or `null`. Names of the step’s request columns work without the step prefix. |
| `Runtime.Text("x")` | The same, as text, and an empty text instead of `null`. |
| `Runtime.Set("x", value)` | Sets a variable for the rest of the row. |
| `Runtime.Get("environment")` | The environment name (`u`, `t` or `pt`). `Runtime.Get("env")` works too. |
| `vars`, `responses`, `env`, `log` | All variables, the responses of earlier steps, the environment name, and the JMeter log. |

The runner rewrites `Runtime.Get/Set/Text(` in script files to its own helper, because `Runtime` in Groovy would otherwise be Java’s `java.lang.Runtime`.

### Translating C# to Groovy

| C# | Groovy |
| --- | --- |
| `var x = ...;` | `def x = ...` |
| `value?.ToString() ?? string.Empty` | `value?.toString() ?: ''` |
| `value.StartsWith("Ä20", StringComparison.Ordinal)` | `value.startsWith('Ä20')` |
| `value[3..]` | `value[3..-1]` |
| `x.ToUpperInvariant()` / `ToLowerInvariant()` | `x.toUpperCase(Locale.ROOT)` / `x.toLowerCase(Locale.ROOT)` |
| `string.IsNullOrEmpty(s)` | `!s` |
| `$"{a}-{b}"` | `"${a}-${b}"` |
| `new Dictionary<string,string>{ ["a"]="b" }` | `[a: 'b']` |

### Example

The C# script of the bfs example, rewritten:

```
def value = Runtime.Get("bfs")?.toString() ?: ''
return value.startsWith('Ä20') ? value[3..-1] : value
```

With `Ä2026-123` it returns `26-123`. The `Templates` folder of the example suite also has `handlaggare.groovy`, a lookup table by environment and user.

### Script as a step

A step with `steptype` Script runs the template (or `stepconfig.inline`) the same way, with the variables of the row. The returned value is the response `output` of the step, so a check on `scriptstep.output` or `<From_response_scriptstep.output_r>` works.

A script is code that runs on your machine with your rights. Only run workbooks and templates that you trust.

## Differences from the original tool and limits

This comparison is based on the original tool’s workbook, logs and settings files. The original C# source was not available, so anything not visible there is listed as unknown, not as supported.

### Works the same

| Area | Status |
| --- | --- |
| Sheets `config`, `request`, `response`; `testcaseindex`, `dataid` | Same layout. |
| Step-prefixed request columns (`createcase.serie`) | Same. |
| `<guid>`, `<randomnumber>`, `<datum>`, `<From_response_...>`, `<From_request_...>`, `{env}` | Same, including the .NET date format rules. |
| Removal of empty JSON members and 2-space formatting | Same. |
| HTTP, GraphQL, CaseQL (forms flattened), File and Script steps | Supported. |
| `header_` columns, `contenttype`, `expectedstatus`, `wait`, `stoponfailure`, `dontrun` | Same. |
| Response operators, `{a\|b}` alternatives, known bugs `<bug: ...>`, `statusCode` | Same. |
| History files in `History/<env>/passed` and `failed` | Same layout. |

### Different

| Area | Original | JMeter version |
| --- | --- | --- |
| Rows | Run in parallel (up to 100 at once). | One after the other. |
| Environments | Several at once. | One per run. |
| Step selection | Choose single steps. | Choose testcases and rows only. |
| Threads, iterations, intervals | Settings in the selection. | Not supported. Use JMeter’s own tools for load, with care, because the runner keeps state for one sequential run. |
| Scripts | C#. | Groovy. C# files must be rewritten. |
| Results window | The tool’s own. | JMeter’s results tree and listeners. |

### Not supported

SQL steps, Browser steps, ActionManual steps, WCF and SOAP steps, `assertonlyresponse`, stages and iterations inside a workbook, multipart file uploads, `Runtime.Get("data")` as published by GraphQL steps, and `_name_` used as an object with members. Such a step fails with a message that names the unsupported feature, so nothing is silently ignored.

### Assumptions that are not confirmed

- `ignoreempty=false` makes a blank expected cell be checked as `{empty}`. The original’s logs only show `ignoreempty=True`.
- Windows integrated login against a real domain has not been tested.
- `setup-libs.ps1` was written without a Windows machine to test on, so report any problem with it.

## Troubleshooting

| Message or symptom | Cause and fix |
| --- | --- |
| `PKIX path building failed` | Java does not trust the internal certificate. Use the Windows trust store or `-Jts.insecure=true` (see HTTPS certificates). |
| `NoSuchMethodError ... Sspi$SecBufferDesc` | Wrong JNA version in `lib`. It must be 4.5.2. Run `setup-libs.ps1` again. |
| 401 Unauthorized | The API wants a login. Check that the three Windows-login libraries are in `lib` and the log says “Windows integrated authentication is on”. Use the real host name in the URL. |
| 415 Unsupported Media Type | The `contenttype` is not what the API expects. Use `json`, `xml`, `text`, `form` or a full media type. |
| `Diary with name _serie_ doesn't exist` or `_serie_` left in the request | No variable has that name for this step. The log lists the variables of the step. Check the column header (`createcase.serie`) and the step name. |
| `Unsupported class file major version` | JMeter runs on Java 22 or later. Use Java 8 to 21. |
| `NoSuchMethodError` or `ClassNotFoundException` about POI, XMLBeans or commons-compress | Old versions in `lib` clash with the new ones. `setup-libs.ps1` moves them to `lib-old-versions`. |
| `Request row N has no response row` | The response sheet lacks `testcaseindex` and `dataid` of that row. |
| `<runscript>: ... is a C# script` | Create the same file with the extension `.groovy` and rewrite it in Groovy. |
| A check fails with `expected X, got Y` and the values look equal | Spaces, line breaks or upper and lower case. Numbers and `true`/`false` are compared in a forgiving way, other text exactly. |
| Empty fields remain in the body | Only empty JSON members are removed. Text that is not JSON is sent as written. |
| Nothing happens when you press Start | The selection window may be behind JMeter. For a run without a window use `-Jts.gui=false` and the `ts.` properties. |

The first place to look is `Logs/<runId>.log` in the suite folder. It names the step and the cell where something went wrong. If you report a problem, include the log, the failing step’s row of the workbook (without passwords), and the JMeter version.
