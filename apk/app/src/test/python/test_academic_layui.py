import json
import unittest
from pathlib import Path
import sys
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"main/python"))
from njfu_mcp.adapters.academic_layui import declared_params, unwrap_page, paginated, serve_table
from njfu_mcp.errors import SchemaChangedError


class Case(unittest.TestCase):
    def test_response(self):
        for kind, src, key in (("exams","kskcmc","测试考试"),("selection","kc_mc","测试选课")):
            raw=json.dumps({"code":0,"count":1,"data":[{src:key,"private_id":"not-for-display","xm":"not-for-display"}]})
            self.assertEqual(unwrap_page(raw,kind),(1,[{"课程名称":key}]))
    def test_query_declaration(self):
        base="https://jwxt.njfu.edu.cn/jsxsd/xsks/xsksap_query"
        self.assertEqual(declared_params("<table data-url='xsksap_list'>",base,"exams"),{})
        for u in ("https://other.invalid/jsxsd/xsks/xsksap_list","/jsxsd/xkgl/drop","xsksap_list?token=not-accepted"):
            self.assertIsNone(declared_params("<table data-url='"+u+"'>",base,"exams"))
            self.assertIsNone(declared_params("""<table lay-data="{url:'"""+u+"""'}">""",base,"exams"))
        for spec in ("url:'xsksap_list'+path", "url:'xsksap_list',method:'POST'"):
            self.assertIsNone(declared_params('<table lay-data="{'+spec+'}">',base,"exams"))
        base="https://jwxt.njfu.edu.cn/jsxsd/xkgl/xsxkjgcx"
        self.assertEqual(declared_params("<table data-url='loadXsxkjgList?lx=xkrz&amp;type=list'>",base,"selection"),{"lx":"xkrz","type":"list"})
        for route in ("https://other.invalid/jsxsd/xkgl/loadXsxkjgList","loadXsxkjgList?token=fixture",
                      "loadXsxkjgList?lx=drop","loadXsxkjgList?type=save","loadXsxkjgList?lx=xkjg&lx=xkrz"):
            page="<table></table><script>table.render({url:'"+route+"',method:'post'})</script>"
            self.assertIsNone(declared_params(page,base,"selection"))
    def test_pagination_and_failure(self):
        values=[json.dumps({"code":"0","count":"2","data":[{"kskcmc":i}]}) for i in ("甲","乙")]
        self.assertEqual([x["课程名称"] for x in paginated(lambda n:values[n-1],"exams")],["甲","乙"])
        with self.assertRaises(SchemaChangedError): paginated(lambda n:values[0],"exams")
        for payload in ({"count":0,"data":[]},{"code":1,"count":0,"data":[]},{"code":0,"count":1,"data":[{"unknown":"x"}]}):
            with self.assertRaises(SchemaChangedError):unwrap_page(json.dumps(payload),"selection")
        self.assertEqual(paginated(lambda n:'{"code":0,"count":0,"data":[]}',"exams"),[])
    def test_template_negotiation(self):
        base="https://jwxt.njfu.edu.cn/jsxsd/xsks/xsksap_query"
        records=[]
        def load(page, params, use_get):
            records.append((page,params,use_get))
            return json.dumps({"code":0,"count":1,"data":[{"kskcmc":"模拟课程"}]})
        self.assertIsNone(serve_table("<table></table>",form_page="",base_url=base,kind="exams",request=load))
        self.assertEqual([],records)
        shell="<table data-url='xsksap_list'></table>"
        self.assertEqual([{"课程名称":"模拟课程"}],serve_table(shell,form_page="",base_url=base,kind="exams",request=load))
        self.assertEqual([(1,{},True)],records)

    def test_unpaged_positive_count_cannot_become_false_empty_on_paging(self):
        with self.assertRaises(SchemaChangedError) as caught:
            serve_table('{"code":0,"count":2,"data":[{"kskcmc":"示例"}]}',form_page="",
                base_url="https://jwxt.njfu.edu.cn/jsxsd/xsks/xsksap_list",kind="exams",
                request=lambda *args:'{"code":0,"count":0,"data":[]}')
        self.assertEqual("exam_pages",caught.exception.kind)
