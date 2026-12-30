#!/usr/bin/env python3
"""Builds test/fixture/ : an appsettings.json and one instance ("Demo") with a workbook, templates and a query.
The workbook follows the layout the TsTesttool-cluad editor writes (sheets config / request / response)."""
import json
from pathlib import Path
import openpyxl

ROOT = Path(__file__).resolve().parent / "fixture"
INST = ROOT / "Suites" / "Demo"
(INST / "Templates").mkdir(parents=True, exist_ok=True)
(INST / "Queries").mkdir(parents=True, exist_ok=True)
(INST / "Files").mkdir(parents=True, exist_ok=True)

BASE = "http://127.0.0.1:8099"
(ROOT / "appsettings.json").write_text(json.dumps({
    "Environments": [{"Name": "u", "BaseUrl": BASE}, {"Name": "t", "BaseUrl": BASE}, {"Name": "pt", "BaseUrl": BASE}],
    "Instances": {"Demo": {"EnvironmentSelection": "t"}},
}, indent=2))

(INST / "Templates" / "create.json").write_text('{"name": "_name_", "city": "_city_"}')
(INST / "Templates" / "greeting.txt").write_text("hello _name_")
(INST / "Queries" / "country.graphql").write_text('query { country(code: "_code_") { name } }')

wb = openpyxl.Workbook()
config = wb.active
config.title = "config"
config.append(["testcaseindex", "testcase", "stepname", "steptype", "enabled", "templetsource", "targeturl", "verb", "contenttype", "wait", "stepconfig", "stoponfailure"])
rows = [
    [1, "Basics", "ListItems", "HTTP", "True", "", "/items", "GET", "", 0, "", ""],
    [None, None, "Create", "HTTP", "True", "Templates/create.json", "/echo/_name_", "POST", "application/json", 0, '{"headers": {"X-Test": "_city_", "Authorization": "Bearer abc"}}', ""],
    [None, None, "Gql", "GraphQL", "True", "Queries/country.graphql", "/graphql", "", "", 0, '{"variables": {"who": "_name_"}}', ""],
    [None, None, "UseFirst", "HTTP", "True", "", "/echo/<From_response_ListItems.items[0].id_r>", "GET", "", 0, "", ""],
    [None, None, "Fail500", "HTTP", "True", "", "/fail", "GET", "", 0, "", ""],
    [None, None, "Disabled", "HTTP", "False", "", "/fail", "GET", "", 0, "", ""],
    [2, "FileAndScript", "WriteIt", "File", "True", "Templates/greeting.txt", "", "", "", 0, '{"action": "write", "path": "Files/out-_dataid_.txt"}', ""],
    [None, None, "ReadIt", "File", "True", "", "", "", "", 0, '{"action": "read", "path": "Files/out-_dataid_.txt"}', ""],
    [None, None, "Calc", "Script", "True", "", "", "", "", 0, '{"inline": "Integer.parseInt(_qty_) * 2"}', ""],
    [3, "StopOnFailure", "A", "HTTP", "True", "", "/items", "GET", "", 0, "", "True"],
    [None, None, "B", "HTTP", "True", "", "/items", "GET", "", 0, "", ""],
    [4, "Timeout", "Slow", "HTTP", "True", "", "/slow", "GET", "", 0, '{"timeout": 1}', ""],
    [None, None, "NextAfterSlow", "HTTP", "True", "", "/items", "GET", "", 0, "", ""],
]
for r in rows:
    config.append(r)

request = wb.create_sheet("request")
request.append(["testcaseindex", "testcase", "dataid", "name", "city", "code", "qty"])
request.append([1, "Basics", "a", "Anna", "Oslo", "SE", ""])
request.append([1, "Basics", "b", "Bo", "Bergen", "NO", ""])
request.append([2, "FileAndScript", "1", "Anna", "", "", 3])
request.append([2, "FileAndScript", "2", "Bo", "", "", 4])
request.append([3, "StopOnFailure", "x", "", "", "", ""])
request.append([4, "Timeout", "y", "", "", "", ""])

response = wb.create_sheet("response")
response.append(["testcaseindex", "testcase", "dataid", "ListItems.statusCode", "{contains}ListItems.items[0].name", "{eq}ListItems.items[1].name",
                 "Create.path", "Create.body.city", "Gql.data.country.name", "UseFirst.path", "Fail500.statusCode", "ReadIt.output", "Calc.output", "A.items[0].name",
                 "{exists}Create.headers.x-test", "{regex}Create.auth", "extractvariable"])
response.append([1, "Basics", "a", 200, "app", "plum <bug: t; pear is not plum>", "/echo/Anna", "_city_", "Sweden", "/echo/7", 500, "", "", "", "", "Bearer.*", ""])
response.append([1, "Basics", "b", 200, "app", "pear", "/echo/Bo", "_city_", "Norway", "/echo/7", 500, "", "", "", "x", "Bearer.*", ""])
response.append([2, "FileAndScript", "1", "", "", "", "", "", "", "", "", "hello Anna", 6, "", "", "", ""])
response.append([2, "FileAndScript", "2", "", "", "", "", "", "", "", "", "hello Bo", 8, "", "", "", ""])
response.append([3, "StopOnFailure", "x", "", "", "", "", "", "", "", "", "", "", "wrong", "", "", ""])
response.append([4, "Timeout", "y", "", "", "", "", "", "", "", "", "", "", "", "", "", ""])
wb.save(INST / "workbook.xlsx")
print("fixture written to", ROOT)
