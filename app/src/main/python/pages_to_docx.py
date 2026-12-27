import os, struct, zipfile

def jpeg_size(data):
    i = 2
    while i < len(data):
        marker, length = data[i + 1], struct.unpack(">H", data[i + 2:i + 4])[0]
        if marker in (0xC0, 0xC1, 0xC2):
            h, w = struct.unpack(">HH", data[i + 5:i + 9])
            return w, h
        i += 2 + length
    raise ValueError("Bad page image")

def convert(folder, out):
    W = "http://schemas.openxmlformats.org/"
    pages = sorted((f for f in os.listdir(folder) if f.endswith(".jpg")), key=lambda f: int(f[:-4]))
    log, body, rels, sect = [], [], [], ""
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for n, name in enumerate(pages, 1):
            data = open(os.path.join(folder, name), "rb").read()
            w, h = (v / 2 for v in jpeg_size(data))
            z.writestr(f"word/media/{name}", data)
            rels.append(f'<Relationship Id="img{n}" Type="{W}officeDocument/2006/relationships/image" Target="media/{name}"/>')
            if sect:
                body.append(f"<w:p><w:pPr>{sect}</w:pPr></w:p>")
            cx, cy = int(w * .97 * 12700), int(h * .97 * 12700)
            body.append(
                '<w:p><w:pPr><w:spacing w:before="0" w:after="0"/><w:jc w:val="center"/></w:pPr><w:r><w:drawing><wp:inline>'
                f'<wp:extent cx="{cx}" cy="{cy}"/><wp:docPr id="{n}" name="Page {n}"/>'
                f'<a:graphic><a:graphicData uri="{W}drawingml/2006/picture"><pic:pic>'
                f'<pic:nvPicPr><pic:cNvPr id="{n}" name="{name}"/><pic:cNvPicPr/></pic:nvPicPr>'
                f'<pic:blipFill><a:blip r:embed="img{n}"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>'
                f'<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="{cx}" cy="{cy}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>'
                '</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>')
            orient = ' w:orient="landscape"' if w > h else ""
            sect = (f'<w:sectPr><w:pgSz w:w="{int(w * 20)}" w:h="{int(h * 20)}"{orient}/>'
                    '<w:pgMar w:top="0" w:right="0" w:bottom="0" w:left="0" w:header="0" w:footer="0" w:gutter="0"/></w:sectPr>')
            log.append(f"page {n}/{len(pages)} added")
        head = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        ns = (f'xmlns:w="{W}wordprocessingml/2006/main" xmlns:r="{W}officeDocument/2006/relationships" '
              f'xmlns:wp="{W}drawingml/2006/wordprocessingDrawing" xmlns:a="{W}drawingml/2006/main" xmlns:pic="{W}drawingml/2006/picture"')
        z.writestr("word/document.xml", f"{head}<w:document {ns}><w:body>{''.join(body)}{sect}</w:body></w:document>")
        z.writestr("[Content_Types].xml", head + f'<Types xmlns="{W}package/2006/content-types">'
            '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
            '<Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/>'
            '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
        z.writestr("_rels/.rels", head + f'<Relationships xmlns="{W}package/2006/relationships"><Relationship Id="rId1" Type="{W}officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
        z.writestr("word/_rels/document.xml.rels", head + f'<Relationships xmlns="{W}package/2006/relationships">{"".join(rels)}</Relationships>')
    return "\n".join(log)
