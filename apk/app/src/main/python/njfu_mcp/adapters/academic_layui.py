"""Read-only Qiangzhi result templates shared by the two academic views.

The known field names come from a documented deployment of the same JWXT product:
https://github.com/Inonvation/JUWPHub/blob/main/scripts/README.md (sections 5.4, 5.8).
Only use this transport variant when THIS server declares its read route or actually
returns the paginated schema. Never execute page scripts, follow untrusted URLs, or
retain entire school responses for diagnostics.
"""
import html
from html.parser import HTMLParser
import json
import re
from urllib.parse import parse_qs, urljoin, urlsplit

from ..errors import AuthExpiredError, MaintenanceError, NjfuError, RateLimitedError, SchemaChangedError

_FIELDS = {
    "exams": {"kskcmc":"课程名称","kcmc":"课程名称","kssj":"考试时间","js_mc":"考场","ksxq":"考试校区",
              "xqmc":"校区","zwh":"座位号","ksccmc":"考试场次","kc_mc":"课程名称",
              "ksdd":"考试地点","ksrq":"考试日期","jsmc":"教室","kskmmc":"科目",
              "kch":"课程编号","kssjms":"考试时间","skjs":"授课教师","kscc":"考试场次"},
    # 'xm' and other identity-like fields are intentionally not copied.
    "selection": {"kc_mc":"课程名称","kcmc":"课程名称","kch":"课程编号","xf":"学分","zxs":"学时",
                  "kclb_mc":"课程类别","kcxz_mc":"课程性质","ktmc":"教学班","sksj":"上课时间",
                  "skdd":"上课地点","shzt":"选课状态","xkzt":"选课状态","skjs":"教师",
                  "jsxm":"教师","jxbmc":"教学班","kclbmc":"课程类别","kcxzmc":"课程性质"},
}
_PATHS = {"exams":"/jsxsd/xsks/xsksap_list","selection":"/jsxsd/xkgl/loadXsxkjgList"}

class _Declared(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.urls=[]
        self.forms=[]
        self.in_script=False
        self.scripts=[]
        self.has_table=False

    def add_spec(self, spec):
        # Parse literals only. Never run a script or concatenate values supplied by the page.
        match = re.search(r"""(?:^|[,{])\s*['"]?url['"]?\s*:\s*(['"])([^'"\\\s]+)\1\s*[,}]""",spec)
        if not match:
            return
        method = re.search(r"""(?i)(?:^|[,{])\s*['"]?method['"]?\s*:\s*([^,}]+)""",spec)
        verb = method[1].strip().strip("'\"").upper() if method else "GET"
        if verb in ("GET","POST"):
            self.urls.append((match[2],verb))

    def handle_starttag(self, tag, attrs):
        if tag=="script":
            self.in_script=True
        if tag in ("iframe","frame","form"):
            a=dict(attrs)
            url=a.get("action" if tag=="form" else "src")
            if url:
                self.forms.append((url,(a.get("method") or "GET").upper() if tag=="form" else "GET"))
        if tag=="table":
            self.has_table=True
            a=dict(attrs)
            if a.get("data-url"):
                self.urls.append((a["data-url"],(a.get("data-method") or "GET").upper()))
            elif a.get("lay-data"):
                self.add_spec(a["lay-data"])

    def handle_endtag(self,tag):
        if tag=="script":
            self.in_script=False

    def handle_data(self,data):
        if self.in_script and "render" in data:
            self.scripts.append(data)

def declared_params(page, base, kind):
    return declared_request(page,base,kind)[0]

def declared_request(page, base, kind, *, html_form=False):
    p=_Declared(); p.feed(page)
    if kind=="selection" and p.has_table and not html_form:
        for script in p.scripts:
            for spec in re.finditer(r"(?s)\btable\s*\.\s*render\s*\(\s*(\{.{0,12000}?\})\s*\)",script):
                p.add_spec(spec[1])
    declarations=[]
    for raw,verb in (p.forms if html_form else p.urls):
        if verb not in ("GET","POST") or (kind=="exams" and verb!="GET"):
            continue
        try:
            url=urlsplit(urljoin(base,raw))
        except ValueError:
            continue
        if (url.scheme not in ("http","https") or url.hostname!="jwxt.njfu.edu.cn"
                or url.netloc.lower()!="jwxt.njfu.edu.cn" or url.path!=_PATHS[kind] or url.fragment):
            continue
        args=parse_qs(url.query,keep_blank_values=True)
        # Never carry arbitrary URLs, credentials, action names or any in-page identifier.
        if set(args)-{"lx","type","xnxqid","xqlb","kw0401id","pageNum","pageSize"}:
            continue
        if kind=="selection":
            if args.get("lx",["xkjg"]) not in (["xkrz"],["xkjg"]) or args.get("type",["list"])!=["list"]:
                continue
            # Some schools distinguish a selection log (lx=xkrz) from final enrollment.
            # Preserve an advertised read-only mode; never fabricate a log query.
            declarations.append(({k:args[k][0] for k in ("lx","type") if k in args},verb=="GET"))
        elif "lx" not in args and "type" not in args:
            return {}, True
    if declarations:
        results=[entry for entry in declarations if entry[0].get("lx")!="xkrz"]
        candidates=results or declarations
        if all(entry==candidates[0] for entry in candidates):
            return candidates[0]
    return None, False

def check_result_status(obj, err):
    """Read gateway/auth failures before a nested empty list; emit fixed app text only."""
    for key in ("statusCode", "status", "code"):
        if key not in obj:
            continue
        value = str(obj[key]).strip().lower()
        if value == "401": raise AuthExpiredError("教务会话失效",system="jwxt")
        if value == "403": raise NjfuError("教务拒绝访问",kind="access_denied",system="jwxt")
        if value == "429": raise RateLimitedError("教务限制访问频率",system="jwxt")
        if re.fullmatch(r"5\d\d",value): raise MaintenanceError("教务暂不可用",system="jwxt")
        if value in ("error","failed","false") or value.startswith("-") or re.fullmatch(r"4\d\d",value):
            raise SchemaChangedError("教务查询未成功",kind=err,system="jwxt")
    if (any(str(obj.get(k,True)).strip().lower() in ("false","0") for k in ("ok","success"))
            or obj.get("error")):
        raise SchemaChangedError("教务查询未成功",kind=err,system="jwxt")


def unwrap_page(raw, kind):
    err="exam_json" if kind=="exams" else "selection_json"
    def fail():
        raise SchemaChangedError("未能核实教务分页结果",kind=err,system="jwxt")
    try:
        obj=json.loads(raw.lstrip("\ufeff").strip())
    except (ValueError,TypeError):
        fail()
    if isinstance(obj,dict):
        check_result_status(obj,err)
    if (not isinstance(obj,dict) or type(obj.get("code")) not in (int,str)
            or str(obj["code"]) not in ("0","200")):
        fail()
    if "data" in obj:
        records, count = obj["data"], obj.get("count")
    else:
        records, count = obj.get("rows"), obj.get("total")
    if not isinstance(records,list):
        fail()
    if type(count) not in (int,str) or not re.fullmatch(r"\d{1,6}",str(count)):
        fail()
    count=int(count)
    if count<len(records):
        fail()
    rows=[]
    for r in records:
        if not isinstance(r,dict):
            fail()
        r={key.lower():val for key,val in r.items()}
        row={}
        aliases=_FIELDS[kind]
        for src,dst in {**aliases,**{v:v for v in aliases.values()}}.items():
            val=r.get(src)
            if val is None or type(val) not in (str,int,float):
                continue
            v=html.unescape(re.sub(r"<[^>]{1,200}>"," ",str(val))).strip()
            if v and v.lower()!="null":
                row[dst]=" ".join(v.split())[:250]
        if kind=="exams" and not row.get("课程名称") and row.get("科目"):
            row["课程名称"]=row.pop("科目")
        if not row.get("课程名称"):
            fail()
        rows.append(row)
    return count,rows

def paginated(read, kind, expected_count=None):
    count, collected=unwrap_page(read(1),kind)
    if expected_count is not None and count != expected_count:
        raise SchemaChangedError("首次分页与已报总数不同，未覆盖原结果",
                                 kind="exam_pages" if kind=="exams" else "selection_pages",system="jwxt")
    if count==0:
        return []
    if not collected:
        raise SchemaChangedError("总数非零但首页无记录",kind="exam_pages" if kind=="exams" else "selection_pages",system="jwxt")
    # A repeated page can arrive in a different row order. Keep row multiplicity;
    # don't merge distinct sessions simply because their course names match.
    def signature(rows):
        return tuple(sorted(tuple(sorted(row.items())) for row in rows))
    seen={signature(collected)}
    for page in range(2,22):
        if len(collected)==count:
            return collected
        current, rows=unwrap_page(read(page),kind)
        sig=signature(rows)
        if current!=count or not rows or sig in seen or len(collected)+len(rows)>count:
            break
        seen.add(sig); collected.extend(rows)
        if len(collected)==count:
            return collected
    raise SchemaChangedError("分页结果不完整，未发布残缺列表",
                             kind="exam_pages" if kind=="exams" else "selection_pages",system="jwxt")

def serve_table(raw, *, form_page, base_url, kind, request):
    """JSON -> checked rows; verified front end declaration -> paged GET; else HTML.
    request uses a FIXED local read endpoint. Its parameters never originate in arbitrary JS.
    None signals normal legacy HTML; [] is a verified empty modern response."""
    as_json = raw.lstrip("\ufeff \t\r\n").startswith(("{","["))
    marker, use_get = (None, False) if as_json else declared_request(raw, base_url, kind)
    if marker is None:
        marker, use_get = declared_request(form_page, base_url, kind)
    if as_json:
        count, rows = unwrap_page(raw, kind)
        if len(rows) == count:
            return rows
        # Re-read page 1 with the same method/page size as the remaining requests.
        # An unpaged initial reply may have used a different server default.
        return paginated(lambda page: request(page, marker, use_get), kind, expected_count=count)
    if marker is not None:
        return paginated(lambda page: request(page, marker, use_get),kind)
    return None
