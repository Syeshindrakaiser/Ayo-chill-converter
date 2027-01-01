package com.example.ui.screens

import android.content.Context
import android.util.Base64
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.components.AyoButton
import com.example.ui.components.AyoOutlinedButton
import java.io.File

/** Builds an offline page that draws the Office file. */
fun office(c: Context, file: File, ext: String): File {
    fun asset(n: String) = c.assets.open(n).bufferedReader().use { it.readText() }
    val page = File(c.cacheDir, "office.html")
    page.bufferedWriter().use { w ->
        w.write("<meta charset='utf-8'><meta name='viewport' content='width=device-width, initial-scale=1, maximum-scale=8, user-scalable=yes'><body style='margin:0;background:#ddd'><div id='out'></div>")
        for (n in listOf("jszip.js", "docx.js", "office.js")) {
            w.write("<script>")
            w.write(asset(n))
            w.write("</script>")
        }
        w.write("<script>show('" + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) + "','$ext')</script>")
    }
    return page
}

// Legacy Excel, read by the bundled SheetJS. Cells are set as text, never as HTML.
fun xls(c: Context, file: File): File {
    val js = c.assets.open("sheetjs.js").bufferedReader().use { it.readText() }
    val data = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
    val show = """try {
        const b = XLSX.read('DATA', {type: 'base64'});
        for (const n of b.SheetNames) {
            document.body.appendChild(document.createElement('h3')).textContent = n;
            const t = document.body.appendChild(document.createElement('table'));
            for (const r of XLSX.utils.sheet_to_json(b.Sheets[n], {header: 1, raw: false, defval: ''}).slice(0, 3000)) {
                const tr = t.insertRow();
                for (const v of r) tr.insertCell().textContent = v;
            }
        }
    } catch (e) { document.body.textContent = 'Cannot open: ' + e.message; }""".replace("DATA", data)
    return File(c.cacheDir, "xls.html").apply {
        writeText("<meta charset='utf-8'><meta name='viewport' content='width=device-width, initial-scale=1'>" +
            "<style>body{font:14px sans-serif}table{border-collapse:collapse}td{border:1px solid #d5d8dd;padding:6px 10px;white-space:nowrap}</style><body>" +
            "<script>" + js + "</script><script>" + show + "</script>")
    }
}

@Composable
fun WebBox(modifier: Modifier, script: Boolean, load: WebView.() -> Unit) {
    AndroidView(
        factory = { WebView(it).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(-1, -1)
            settings.javaScriptEnabled = script
            settings.blockNetworkLoads = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            // Keep the document's own text sizes, or wide lines get cut off
            settings.textZoom = 100
            settings.minimumFontSize = 1
            settings.minimumLogicalFontSize = 1
            load()
        } },
        onRelease = { it.destroy() },
        modifier = modifier
    )
}

@Composable
fun HtmlChoice(html: String, modifier: Modifier) {
    var run by remember(html) { mutableStateOf<Boolean?>(null) }
    Column(modifier.background(Color.White)) {
        if (run == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Rounded.Code,
                    contentDescription = null,
                    tint = Indigo,
                    modifier = Modifier.size(64.dp)
                )
                Text(
                    text = "HTML file detected",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1F1F2E)
                )
                Text(
                    text = "Choose how to open this file. Run HTML only if you trust it — internet access stays blocked.",
                    fontSize = 14.sp,
                    color = Color(0xFF666677),
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(4.dp))
                AyoButton(
                    onClick = { run = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("html_run_button")
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                    Text("Run HTML")
                }
                AyoOutlinedButton(
                    onClick = { run = false },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("html_view_text_button"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Description, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                    Text("View HTML as text")
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = run == true,
                    onClick = { run = true },
                    label = { Text("Run HTML") },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("html_chip_run")
                )
                FilterChip(
                    selected = run == false,
                    onClick = { run = false },
                    label = { Text("View HTML as text") },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("html_chip_text")
                )
            }
            val box = Modifier.fillMaxWidth().weight(1f)
            if (run == true) {
                key(html) {
                    WebBox(box, true) {
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                    }
                }
            } else {
                TextPad(html, box)
            }
        }
    }
}
