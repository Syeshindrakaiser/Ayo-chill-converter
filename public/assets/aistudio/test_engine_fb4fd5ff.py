"""Run: python test_engine.py"""
import tempfile, traceback
from pathlib import Path
from PIL import Image
from docx import Document
from openpyxl import Workbook
from pptx import Presentation
from engine import convert_file

d = Path(tempfile.mkdtemp()); out = d / "out"
(d/"t.txt").write_text("Hello ñ 中文\n    indented\n", encoding="utf-8")
(d/"c.csv").write_text('id,name\n007,"a,b"\n=1+1,x\n', encoding="utf-8")
doc = Document(); doc.add_paragraph("before"); doc.add_table(1,1).cell(0,0).text="cell"; doc.add_paragraph("after"); doc.save(d/"w.docx")
wb = Workbook(); wb.active.append([1,2]); wb.create_sheet("two").append([3]); wb.save(d/"x.xlsx")
p = Presentation(); p.slides.add_slide(p.slide_layouts[0]).shapes.title.text="Hi"; p.save(d/"p.pptx")
Image.new("RGBA",(40,20),(0,0,0,0)).save(d/"i.png")
pages=[Image.new("RGB",(200,300),c) for c in ("red","blue")]
pages[0].save(d/"m.pdf", save_all=True, append_images=pages[1:])

cases = {"t.txt":["pdf","docx"], "c.csv":["xlsx","pdf"], "w.docx":["pdf","txt"], "x.xlsx":["pdf","csv"],
         "p.pptx":["pdf"], "i.png":["pdf","jpg"], "m.pdf":["png","jpg","pptx","docx","txt"]}
for name, fmts in cases.items():
    for f in fmts:
        try: print("OK  ", name, "->", convert_file(d/name, f, out).name)
        except Exception as e: print("FAIL", name, "->", f, "|", type(e).__name__, e)

assert (out/"w.txt").read_text().split("\n") == ["before","cell","after"]
assert Image.open(out/"i.jpg").getpixel((5,5)) == (255,255,255)
assert (out/"m_page2.png").exists()
assert len(list(out.glob("x*.csv"))) == 2
assert convert_file(d/"i.png","jpg",out).name == "i_1.jpg"
from openpyxl import load_workbook
ws = load_workbook(out/"c.xlsx").active
assert ws["A2"].value == "007" and ws["A3"].data_type == "s"
import pypdfium2 as P
t = P.PdfDocument(str(out/"t.pdf"))[0].get_textpage().get_text_bounded()
assert "ñ" in t and "中文" in t, t
print("ALL CHECKS PASSED")
