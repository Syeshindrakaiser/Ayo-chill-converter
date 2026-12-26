import csv, shutil, subprocess, tempfile
from pathlib import Path

IMAGES = (".jpg", ".jpeg", ".png", ".webp", ".bmp", ".tif", ".tiff")

def find_libreoffice():
    return shutil.which("libreoffice") or shutil.which("soffice")

def unique(path):
    """Never overwrite an existing file."""
    n, new = 1, path
    while new.exists():
        new = path.with_name(f"{path.stem}_{n}{path.suffix}")
        n += 1
    return new

def read_text(src):
    data = src.read_bytes()
    if data[:2] in (b"\xff\xfe", b"\xfe\xff"):
        return data.decode("utf-16")
    try:
        return data.decode("utf-8-sig")
    except UnicodeDecodeError:
        return data.decode("cp1252", errors="replace")

def office(src, out, fmt):
    binary = find_libreoffice()
    if not binary:
        raise RuntimeError("LibreOffice is required for this conversion. Install it, then try again.")
    with tempfile.TemporaryDirectory() as tmp:
        cmd = [binary, f"-env:UserInstallation={Path(tmp, 'profile').as_uri()}", "--headless",
               "--convert-to", fmt, "--outdir", tmp, str(src.resolve())]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        made = Path(tmp, f"{src.stem}.{fmt}")
        if r.returncode != 0 or not made.exists():
            raise RuntimeError((r.stderr or r.stdout or "LibreOffice conversion failed.").strip())
        shutil.move(made, out)

def pdf_convert(src, fmt, out):
    if fmt == "docx":
        from pdf2docx import Converter
        cv = Converter(str(src))
        try: cv.convert(str(out))
        finally: cv.close()
        return out
    import pypdfium2 as pdfium
    doc = pdfium.PdfDocument(str(src))
    try:
        if fmt == "txt":
            text = "\n\n".join(p.get_textpage().get_text_bounded() for p in doc)
            if not text.strip():
                raise ValueError("No text found. This looks like a scanned PDF, which needs OCR.")
            out.write_text(text.replace("\r\n", "\n"), encoding="utf-8")
        elif fmt == "pptx":
            from pptx import Presentation
            import io
            prs = Presentation()
            w, h = doc[0].get_size()
            prs.slide_width, prs.slide_height = int(w * 12700), int(h * 12700)
            for page in doc:
                buf = io.BytesIO()
                page.render(scale=2).to_pil().save(buf, "PNG")
                pw, ph = page.get_size()
                k = min(prs.slide_width / pw, prs.slide_height / ph)
                sw, sh = int(pw * k), int(ph * k)
                prs.slides.add_slide(prs.slide_layouts[6]).shapes.add_picture(
                    buf, (prs.slide_width - sw) // 2, (prs.slide_height - sh) // 2, sw, sh)
            prs.save(str(out))
        elif fmt in ("png", "jpg"):
            first = None
            for i, page in enumerate(doc, 1):
                target = out if len(doc) == 1 else unique(out.with_name(f"{out.stem}_page{i}.{fmt}"))
                page.render(scale=2).to_pil().convert("RGB").save(target, quality=95)
                first = first or target
            return first
        else:
            raise ValueError(f"PDF to {fmt.upper()} is not supported.")
    finally:
        doc.close()
    return out

def image_convert(src, fmt, out):
    from PIL import Image, ImageOps, ImageSequence
    with Image.open(src) as im:
        frames = []
        for f in ImageSequence.Iterator(im):
            f = ImageOps.exif_transpose(f.copy()).convert("RGBA")
            if fmt != "png":
                bg = Image.new("RGB", f.size, "white")
                bg.paste(f, mask=f.getchannel("A"))
                f = bg
            frames.append(f)
    if fmt == "pdf":
        frames[0].save(out, "PDF", resolution=150, save_all=True, append_images=frames[1:])
    else:
        frames[0].save(out, "PNG" if fmt == "png" else "JPEG", quality=95)
    return out

def docx_text(src):
    from docx import Document
    from docx.table import Table
    lines = []
    for block in Document(str(src)).iter_inner_content():
        if isinstance(block, Table):
            lines += ["\t".join(c.text for c in row.cells) for row in block.rows]
        else:
            lines.append(block.text)
    return "\n".join(lines)

def convert_file(src, dest_format, output_dir):
    src, fmt = Path(src), dest_format.lower().lstrip(".")
    ext = src.suffix.lower()
    output_dir = Path(output_dir).resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    out = unique(output_dir / f"{src.stem}.{fmt}")

    if ext == ".pdf":
        out = pdf_convert(src, fmt, out)
    elif ext in IMAGES and fmt in ("pdf", "png", "jpg"):
        out = image_convert(src, fmt, out)
    elif ext == ".docx" and fmt == "txt":
        out.write_text(docx_text(src), encoding="utf-8")
    elif ext == ".txt" and fmt == "docx":
        from docx import Document
        doc = Document()
        for line in read_text(src).splitlines():
            doc.add_paragraph("".join(c for c in line if c >= " " or c == "\t"))
        doc.save(str(out))
    elif ext == ".txt" and fmt == "pdf":
        with tempfile.TemporaryDirectory() as tmp:
            if find_libreoffice():  # handles Unicode and indentation
                office(convert_file(src, "docx", tmp), out, "pdf")
            else:
                raise RuntimeError("LibreOffice is required for TXT to PDF.")
    elif ext == ".csv" and fmt == "xlsx":
        from openpyxl import Workbook
        wb = Workbook()
        for row in csv.reader(read_text(src).splitlines(keepends=True)):
            wb.active.append(row)  # kept as text so leading zeros survive
            for cell in wb.active[wb.active.max_row]:
                cell.data_type = "s" if cell.value is not None else cell.data_type
        wb.save(out)
    elif ext == ".xlsx" and fmt == "csv":
        from openpyxl import load_workbook
        wb = load_workbook(src, data_only=True, read_only=True)
        first = None
        for ws in wb.worksheets:
            target = out if len(wb.worksheets) == 1 else unique(out.with_name(f"{out.stem}_{ws.title}.csv"))
            with open(target, "w", newline="", encoding="utf-8-sig") as f:
                csv.writer(f).writerows(ws.iter_rows(values_only=True))
            first = first or target
        wb.close()
        out = first
    elif ext == ".xls" and fmt == "csv":
        office(src, out, "csv")
    elif (ext, fmt) in {(".docx", "pdf"), (".xlsx", "pdf"), (".xls", "pdf"), (".xls", "xlsx"),
                        (".pptx", "pdf"), (".csv", "pdf")}:
        office(src, out, fmt)
    else:
        raise ValueError(f"{ext} to {fmt.upper()} is not supported.")

    if not out.exists():
        raise RuntimeError("The conversion engine did not produce a file.")
    return out
