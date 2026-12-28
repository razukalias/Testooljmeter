#!/usr/bin/env python3
"""Builds example/ : appsettings.json and the instance "HttpVerbs" (workbook + templates) for TsMockServer.exe.
Run:  python tools/make_example.py      (needs: pip install openpyxl)"""
import json
from pathlib import Path
import openpyxl
from openpyxl.styles import Font

ROOT = Path(__file__).resolve().parent.parent / "example"
INST = ROOT / "Instances" / "HttpVerbs"
(INST / "Templates").mkdir(parents=True, exist_ok=True)
(INST / "Queries").mkdir(parents=True, exist_ok=True)

BASE = "http://127.0.0.1:8099"
(ROOT / "appsettings.json").write_text(json.dumps({
    "Environments": [{"Name": "u", "BaseUrl": BASE}, {"Name": "t", "BaseUrl": BASE}, {"Name": "pt", "BaseUrl": BASE}],
    "Instances": {"HttpVerbs": {"EnvironmentSelection": "t"}},
}, indent=2) + "\n")

T = INST / "Templates"
(T / "item-create.json").write_text('{"name": "_name_", "price": _price_}')
(T / "item-replace.json").write_text('{"name": "_name_ v2", "price": _newprice_}\n')
(T / "item-patch.json").write_text('{"price": _patchprice_}\n')
(T / "login.json").write_text('{"user": "_user_", "pass": "_pass_"}\n')
(T / "form.txt").write_text("name=_name_&city=_city_")
(T / "note.txt").write_text("hello _name_")
(INST / "Queries" / "country.graphql").write_text('query { country(code: "_code_") { name } }\n')

HDR = ["testcaseindex", "testcase", "stepname", "steptype", "enabled", "templetsource", "targeturl",
       "verb", "contenttype", "wait", "stepconfig", "stoponfailure"]
ID = "<From_response_Create.id_r>"
J = "application/json"
steps = [
    # 1  full create / read / replace / patch / delete cycle
    [1, "CRUD flow", "Create", "HTTP", "True", "Templates/item-create.json", "/api/items", "POST", J, 0, "", "True"],
    [None, None, "GetCreated", "HTTP", "True", "", f"/api/items/{ID}", "GET", "", 0, "", ""],
    [None, None, "Replace", "HTTP", "True", "Templates/item-replace.json", f"/api/items/{ID}", "PUT", J, 0, "", ""],
    [None, None, "Patch", "HTTP", "True", "Templates/item-patch.json", f"/api/items/{ID}", "PATCH", J, 0, "", ""],
    [None, None, "Delete", "HTTP", "True", "", f"/api/items/{ID}", "DELETE", "", 0, "", ""],
    [None, None, "GetDeleted", "HTTP", "True", "", f"/api/items/{ID}", "GET", "", 0, "", ""],
    # 2  other verbs, query string, headers
    [2, "Read variants", "Health", "HTTP", "True", "", "/api/health", "GET", "", 0, "", ""],
    [None, None, "ListFiltered", "HTTP", "True", "", "/api/items?q=pl&limit=5", "GET", "", 0, "", ""],
    [None, None, "GetSeed", "HTTP", "True", "", "/api/items/2", "GET", "", 0, "", ""],
    [None, None, "Head", "HTTP", "True", "", "/api/items/2", "HEAD", "", 0, "", ""],
    [None, None, "Options", "HTTP", "True", "", "/api/items", "OPTIONS", "", 0, "", ""],
    [None, None, "EchoHeader", "HTTP", "True", "", "/api/echo/trace?run=_dataid_", "GET", "", 0, '{"headers": {"X-Trace": "trace-_dataid_"}}', ""],
    [None, None, "EnvInUrl", "HTTP", "True", "", "/api/echo/{env}", "GET", "", 0, "", ""],
    [None, None, "Purge", "HTTP", "True", "", "/api/echo/purge", "PURGE", "", 0, "", ""],
    # 3  login, then use the token
    [3, "Login and token", "Login", "HTTP", "True", "Templates/login.json", "/api/login", "POST", J, 0, "", "True"],
    [None, None, "Secure", "HTTP", "True", "", "/api/secure", "GET", "", 0, '{"headers": {"Authorization": "Bearer <From_response_Login.token_r>"}}', ""],
    [None, None, "SecureNoToken", "HTTP", "True", "", "/api/secure", "GET", "", 0, "", ""],
    # 4  status codes, form body, delay
    [4, "Status and body types", "NotFound", "HTTP", "True", "", "/api/status/404", "GET", "", 0, "", ""],
    [None, None, "Teapot", "HTTP", "True", "", "/api/status/418", "GET", "", 0, "", ""],
    [None, None, "Unavailable", "HTTP", "True", "", "/api/status/503", "POST", "", 0, "", ""],
    [None, None, "FormPost", "HTTP", "True", "Templates/form.txt", "/api/echo/form", "POST", "application/x-www-form-urlencoded", 0, "", ""],
    [None, None, "Delay", "HTTP", "True", "", "/api/delay/300", "GET", "", 0, "", ""],
    # 5  GraphQL
    [5, "GraphQL", "Country", "GraphQL", "True", "Queries/country.graphql", "/graphql", "", "", 0, "", ""],
    [None, None, "CaseQL", "CaseQL", "True", "Queries/country.graphql", "/graphql", "", "", 0, '{"variables": {"code": "_*code*_", "n": "_*n*_"}}', ""],
    # 6  file and script steps
    [6, "File and script", "WriteNote", "File", "True", "Templates/note.txt", "", "", "", 0, '{"action": "write", "path": "Files/note-_dataid_.txt"}', ""],
    [None, None, "ReadNote", "File", "True", "", "", "", "", 0, '{"action": "read", "path": "Files/note-_dataid_.txt"}', ""],
    [None, None, "Calc", "Script", "True", "", "", "", "", 0, '{"inline": "Integer.parseInt(_price_) * 2"}', ""],
]

# request sheet: one row per data set (the testcase runs once per row)
REQ_HDR = ["testcaseindex", "testcase", "dataid", "name", "price", "newprice", "patchprice", "user", "pass", "city", "code", "n"]
req = [
    [1, "CRUD flow", "a", "kiwi", 5, 6, 9, "", "", "", "", ""],
    [1, "CRUD flow", "b", "mango", 20, 22, 25, "", "", "", "", ""],
    [2, "Read variants", "a", "", "", "", "", "", "", "", "", ""],
    [3, "Login and token", "a", "", "", "", "", "demo", "demo", "", "", ""],
    [4, "Status and body types", "a", "Anna", "", "", "", "", "", "Oslo", "", ""],
    [5, "GraphQL", "se", "", "", "", "", "", "", "", "SE", 5],
    [5, "GraphQL", "no", "", "", "", "", "", "", "", "NO", 7],
    [6, "File and script", "1", "Anna", 3, "", "", "", "", "", "", ""],
    [6, "File and script", "2", "Bo", 4, "", "", "", "", "", "", ""],
]

# response sheet: what each row must return. Blank = no check. Default compare is "equals";
# {contains} {exists} {regex} change it. "<bug: env; text>" marks a known bug for that environment.
cols = ["Create.statusCode", "Create.name", "{contains}Create.headers.location", "GetCreated.statusCode", "GetCreated.name",
        "Replace.statusCode", "Replace.name", "Patch.price", "Patch.name", "Delete.statusCode", "GetDeleted.statusCode", "GetDeleted.error",
        "Health.state", "ListFiltered.count", "{contains}ListFiltered.items[0].name", "GetSeed.name", "Head.statusCode", "Head.headers.x-item-name",
        "Options.statusCode", "{contains}Options.headers.allow", "EchoHeader.headers.x-trace", "EchoHeader.query.run", "Purge.method", "EnvInUrl.path",
        "Login.statusCode", "{exists}Login.token", "Secure.statusCode", "Secure.user", "SecureNoToken.statusCode",
        "NotFound.statusCode", "Teapot.statusCode", "Unavailable.statusCode", "FormPost.form.name", "FormPost.form.city", "Delay.statusCode",
        "Country.data.country.name", "CaseQL.data.country.name", "CaseQL.variables.n", "ReadNote.output", "Calc.output"]
RESP = {
    ("CRUD flow", "a"): {"Create.statusCode": 201, "Create.name": "_name_", "{contains}Create.headers.location": "/api/items/", "GetCreated.statusCode": 200,
                         "GetCreated.name": "_name_", "Replace.statusCode": 200, "Replace.name": "_name_ v2", "Patch.price": "_patchprice_",
                         "Patch.name": "_name_ v2", "Delete.statusCode": 204, "GetDeleted.statusCode": 404, "GetDeleted.error": "not found"},
    ("CRUD flow", "b"): {"Create.statusCode": 201, "Create.name": "_name_", "{contains}Create.headers.location": "/api/items/", "GetCreated.statusCode": 200,
                         "GetCreated.name": "_name_", "Replace.statusCode": 200, "Replace.name": "_name_ v2", "Patch.price": "_patchprice_",
                         "Patch.name": "_name_ v2", "Delete.statusCode": 204, "GetDeleted.statusCode": 404, "GetDeleted.error": "not found"},
    ("Read variants", "a"): {"Health.state": "ok", "ListFiltered.count": 2, "{contains}ListFiltered.items[0].name": "pl", "GetSeed.name": "pear",
                             "Head.statusCode": 200, "Head.headers.x-item-name": "pear", "Options.statusCode": 204, "{contains}Options.headers.allow": "POST",
                             "EchoHeader.headers.x-trace": "trace-_dataid_", "EchoHeader.query.run": "_dataid_", "Purge.method": "PURGE", "EnvInUrl.path": "/api/echo/_env_"},
    ("Login and token", "a"): {"Login.statusCode": 200, "{exists}Login.token": "x", "Secure.statusCode": 200, "Secure.user": "_user_", "SecureNoToken.statusCode": 401},
    ("Status and body types", "a"): {"NotFound.statusCode": 404, "Teapot.statusCode": 418, "Unavailable.statusCode": 503,
                                     "FormPost.form.name": "_name_", "FormPost.form.city": "_city_", "Delay.statusCode": 200},
    ("GraphQL", "se"): {"Country.data.country.name": "Sweden", "CaseQL.data.country.name": "Sweden", "CaseQL.variables.n": 5},
    ("GraphQL", "no"): {"Country.data.country.name": "Norway", "CaseQL.data.country.name": "Norway", "CaseQL.variables.n": 7},
    ("File and script", "1"): {"ReadNote.output": "hello _name_", "Calc.output": 6},
    ("File and script", "2"): {"ReadNote.output": "hello _name_", "Calc.output": 8},
}

wb = openpyxl.Workbook()
c = wb.active
c.title = "config"
c.append(HDR)
for r in steps:
    c.append(r)
q = wb.create_sheet("request")
q.append(REQ_HDR)
for r in req:
    q.append(r)
p = wb.create_sheet("response")
p.append(["testcaseindex", "testcase", "dataid"] + cols)
for r in req:
    exp = RESP[(r[1], r[2])]
    p.append([r[0], r[1], r[2]] + [exp.get(k, "") for k in cols])
for ws in wb.worksheets:
    for cell in ws[1]:
        cell.font = Font(bold=True)
    ws.freeze_panes = "A2"
    for col in ws.columns:
        ws.column_dimensions[col[0].column_letter].width = min(48, max(10, max(len(str(x.value or "")) for x in col) + 2))
wb.save(INST / "HttpVerbs.xlsx")
print("example written to", ROOT)
