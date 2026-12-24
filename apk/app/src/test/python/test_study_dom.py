"""Offline school-menu fixture: nested same-origin frame + a matching unrelated action."""
from pathlib import Path
import unittest
import shutil
import subprocess


@unittest.skipUnless(shutil.which("node"), "node is needed for the packaged JS fixture")
class StudyMenuDOM(unittest.TestCase):
    def test_academic_diagnostic_counts_structure_without_opening_private_values(self):
        js = (Path(__file__).resolve().parents[2] / "main/assets/academic-structure.js").read_text("utf-8")
        harness = r"""
const assert=require("node:assert/strict");
global.location={origin:"https://jwxt.njfu.edu.cn"};
const table={hasAttribute:k=>k==="data-url",querySelector:q=>q.includes("tbody")||q.includes("thead")};
const child={location,querySelectorAll:q=>q==="table"?[table]:[]};
const bad={ get contentDocument(){throw Error("private frame");} };
const root={querySelectorAll:q=>q==="table"?[table]:q==="form"?[{}]:q==="iframe,frame"?[{contentDocument:child},bad]:[]};
Object.defineProperty(table,"textContent",{get(){throw Error("private cell");}});
Object.defineProperty(root,"cookie",{get(){throw Error("private cookie");}});
global.document=root;
assert.deepEqual(diag(),[2,2,1,1,1,2,0,2]);
location.origin="https://uia.njfu.edu.cn"; assert.equal(diag(),null);
"""
        subprocess.run(["node","-"], input="const diag="+js+";\n"+harness, encoding="utf-8",
                       capture_output=True, check=True, timeout=8)

    def test_points_out_legacy_framed_menu_without_activating_it(self):
        script = (Path(__file__).resolve().parents[2] / "main/assets/study.js").read_text("utf-8")
        harness = r"""
const assert=require("node:assert/strict");
global.location={protocol:"https:",hostname:"jwxt.njfu.edu.cn"};
function makeDoc(){
  return {frames:[],links:[],defaultView:{getComputedStyle:()=>({visibility:"visible"})},
    querySelectorAll(q){ return q==="iframe,frame" ? this.frames : this.links }};
}
const a=makeDoc(), b=makeDoc(), c=makeDoc(); global.document=a;
for (const [parent,child] of [[a,b],[b,c]]) {
  const frame={contentDocument:child,getClientRects:()=>[{}],scrollIntoView(){}};
  parent.frames.push(frame); child.defaultView.frameElement=frame;
}
let activated=0;
for(const title of ["网上选课","学生评教","提交"]){
 c.links.push({innerText:title,ownerDocument:c,style:{},getClientRects:()=>[{}],
   getAttribute:()=>"#",closest:()=>null,scrollIntoView(){},click(){activated++}});
}
assert.equal(study("enrollment"),true); assert.ok(c.links[0].style.outline);
assert.equal(study("evaluation"),true); assert.ok(c.links[1].style.outline);
assert.equal(c.links[2].style.outline,undefined); assert.equal(activated,0);
location.hostname="example.invalid"; assert.equal(study("evaluation"),null);
"""
        subprocess.run(["node", "-"], input="const study=" + script + ";\n" + harness,
                       encoding="utf-8", check=True, capture_output=True, timeout=8)
