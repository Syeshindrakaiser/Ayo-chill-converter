import sys, traceback
from pathlib import Path
from datetime import datetime

from PySide6.QtCore import Qt, QThread, Signal
from PySide6.QtGui import QFont, QColor
from PySide6.QtWidgets import (
    QApplication, QMainWindow, QWidget, QVBoxLayout, QHBoxLayout, QLabel,
    QPushButton, QListWidget, QListWidgetItem, QFileDialog, QComboBox,
    QFrame, QStackedWidget, QMessageBox, QProgressBar, QLineEdit,
    QTableWidget, QTableWidgetItem, QHeaderView, QCheckBox
)

from engine import convert_file, find_libreoffice

APP_NAME = "YO HYDROGEN"
SUPPORTED = {
    ".pdf": ["docx", "txt", "pptx", "png", "jpg"],
    ".docx": ["pdf", "txt"],
    ".xlsx": ["pdf", "csv"],
    ".xls": ["pdf", "xlsx", "csv"],
    ".pptx": ["pdf"],
    ".txt": ["pdf", "docx"],
    ".csv": ["xlsx", "pdf"],
    ".jpg": ["pdf", "png"],
    ".jpeg": ["pdf", "png"],
    ".png": ["pdf", "jpg"],
    ".webp": ["pdf", "png", "jpg"],
    ".bmp": ["pdf", "png", "jpg"],
    ".tif": ["pdf", "png", "jpg"],
    ".tiff": ["pdf", "png", "jpg"],
}

class ConvertWorker(QThread):
    finished_ok = Signal(str)
    failed = Signal(str)
    def __init__(self, src, fmt, outdir):
        super().__init__()
        self.src, self.fmt, self.outdir = src, fmt, outdir
    def run(self):
        try:
            self.finished_ok.emit(str(convert_file(self.src, self.fmt, self.outdir)))
        except Exception as e:
            self.failed.emit(f"{e}\n\n{traceback.format_exc(limit=3)}")

class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("YO HYDROGEN — Offline File Converter")
        self.resize(1120, 720)
        self.setMinimumSize(900, 600)
        self.source = None
        self.history = []
        root = QWidget()
        self.setCentralWidget(root)
        layout = QHBoxLayout(root)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)

        side = QFrame()
        side.setObjectName("sidebar")
        side.setFixedWidth(225)
        sl = QVBoxLayout(side)
        sl.setContentsMargins(18, 24, 18, 18)
        brand = QLabel("◈  YO HYDROGEN")
        brand.setObjectName("brand")
        sl.addWidget(brand)
        sub = QLabel("OFFLINE DOCUMENT TOOLS")
        sub.setObjectName("subbrand")
        sl.addWidget(sub)
        sl.addSpacing(28)
        self.nav = QListWidget()
        self.nav.setObjectName("navigation")
        for label in ["Home", "Convert files", "Conversion history", "Settings"]:
            self.nav.addItem(QListWidgetItem(label))
        self.nav.setCurrentRow(0)
        sl.addWidget(self.nav)
        sl.addStretch()
        offline = QLabel("●  OFFLINE MODE\nFiles stay on this device")
        offline.setObjectName("offline")
        sl.addWidget(offline)
        layout.addWidget(side)

        main = QWidget()
        ml = QVBoxLayout(main)
        ml.setContentsMargins(34, 28, 34, 24)
        ml.setSpacing(16)
        self.pages = QStackedWidget()
        ml.addWidget(self.pages)
        layout.addWidget(main, 1)

        self.pages.addWidget(self.home_page())
        self.pages.addWidget(self.convert_page())
        self.pages.addWidget(self.history_page())
        self.pages.addWidget(self.settings_page())
        self.nav.currentRowChanged.connect(self.pages.setCurrentIndex)
        self.apply_style()

    def heading(self, title, desc):
        w = QWidget(); l = QVBoxLayout(w); l.setContentsMargins(0,0,0,0); l.setSpacing(5)
        t = QLabel(title); t.setObjectName("pageTitle")
        d = QLabel(desc); d.setObjectName("pageDesc"); d.setWordWrap(True)
        l.addWidget(t); l.addWidget(d)
        return w

    def home_page(self):
        w = QWidget(); l = QVBoxLayout(w); l.setSpacing(22)
        l.addWidget(self.heading("Your documents. One simple workspace.", "Convert common document formats locally, without uploading files to a server."))
        hero = QFrame(); hero.setObjectName("hero")
        hl = QVBoxLayout(hero); hl.setContentsMargins(26,24,26,24)
        h = QLabel("Make file conversion simple."); h.setObjectName("heroTitle")
        p = QLabel("Choose a file, select an output format, and convert. Your original file is never changed.")
        p.setObjectName("heroDesc"); p.setWordWrap(True)
        b = QPushButton("＋  Choose a file to convert"); b.setObjectName("primary")
        b.clicked.connect(lambda: self.nav.setCurrentRow(1))
        hl.addWidget(h); hl.addWidget(p); hl.addSpacing(12); hl.addWidget(b, 0, Qt.AlignLeft)
        l.addWidget(hero)
        l.addWidget(QLabel("SUPPORTED DOCUMENT TYPES"), alignment=Qt.AlignLeft)
        grid = QHBoxLayout()
        for name, desc in [("PDF","Portable documents"),("DOCX","Word documents"),("XLSX","Spreadsheets"),("PPTX","Presentations"),("TXT","Text files"),("IMAGES","JPG, PNG, WEBP")]:
            card = QFrame(); card.setObjectName("formatCard")
            cl = QVBoxLayout(card); cl.setContentsMargins(14,16,14,16)
            a = QLabel(name); a.setObjectName("formatName")
            d = QLabel(desc); d.setObjectName("formatDesc")
            cl.addWidget(a); cl.addWidget(d); grid.addWidget(card)
        l.addLayout(grid)
        note = QLabel("Some conversions require local desktop engines such as LibreOffice. YO HYDROGEN checks for them when needed.")
        note.setObjectName("hint"); note.setWordWrap(True); l.addWidget(note)
        l.addStretch()
        return w

    def convert_page(self):
        w = QWidget(); l = QVBoxLayout(w); l.setSpacing(18)
        l.addWidget(self.heading("Convert files", "Select one document and choose the format you want to create."))
        self.drop = QFrame(); self.drop.setObjectName("dropzone")
        dl = QVBoxLayout(self.drop); dl.setAlignment(Qt.AlignCenter)
        self.file_label = QLabel("＋"); self.file_label.setObjectName("dropPlus")
        self.file_name = QLabel("Choose a file from your device"); self.file_name.setObjectName("dropTitle")
        self.file_detail = QLabel("PDF · DOCX · XLSX · PPTX · TXT · CSV · Images"); self.file_detail.setObjectName("dropDesc")
        choose = QPushButton("Browse files"); choose.setObjectName("secondary")
        choose.clicked.connect(self.pick_file)
        dl.addWidget(self.file_label, 0, Qt.AlignCenter); dl.addWidget(self.file_name, 0, Qt.AlignCenter)
        dl.addWidget(self.file_detail, 0, Qt.AlignCenter); dl.addSpacing(8); dl.addWidget(choose, 0, Qt.AlignCenter)
        l.addWidget(self.drop)
        row = QHBoxLayout()
        col1 = QVBoxLayout(); col1.addWidget(QLabel("OUTPUT FORMAT"))
        self.format_combo = QComboBox(); col1.addWidget(self.format_combo)
        col2 = QVBoxLayout(); col2.addWidget(QLabel("SAVE TO"))
        self.output_edit = QLineEdit(str(Path.home() / "Documents" / "YO HYDROGEN"))
        browse = QPushButton("Browse"); browse.setObjectName("secondary")
        browse.clicked.connect(self.pick_output)
        outrow = QHBoxLayout(); outrow.addWidget(self.output_edit,1); outrow.addWidget(browse); col2.addLayout(outrow)
        row.addLayout(col1,1); row.addLayout(col2,2); l.addLayout(row)
        self.progress = QProgressBar(); self.progress.setRange(0,0); self.progress.hide(); l.addWidget(self.progress)
        self.status = QLabel("Ready when you are."); self.status.setObjectName("hint"); l.addWidget(self.status)
        self.convert_btn = QPushButton("Convert file"); self.convert_btn.setObjectName("primary")
        self.convert_btn.clicked.connect(self.start_conversion); l.addWidget(self.convert_btn,0,Qt.AlignLeft)
        l.addStretch()
        return w

    def history_page(self):
        w = QWidget(); l = QVBoxLayout(w); l.setSpacing(16)
        l.addWidget(self.heading("Conversion history", "Files converted during this session."))
        self.history_table = QTableWidget(0,3)
        self.history_table.setHorizontalHeaderLabels(["FILE","OUTPUT","STATUS"])
        self.history_table.horizontalHeader().setSectionResizeMode(0,QHeaderView.Stretch)
        self.history_table.horizontalHeader().setSectionResizeMode(1,QHeaderView.Stretch)
        self.history_table.horizontalHeader().setSectionResizeMode(2,QHeaderView.ResizeToContents)
        self.history_table.setEditTriggers(QTableWidget.NoEditTriggers)
        l.addWidget(self.history_table)
        return w

    def settings_page(self):
        w = QWidget(); l = QVBoxLayout(w); l.setSpacing(16)
        l.addWidget(self.heading("Settings", "A few details about local conversion."))
        card = QFrame(); card.setObjectName("settingsCard")
        c = QVBoxLayout(card)
        c.addWidget(QLabel("Privacy"))
        c.addWidget(QLabel("Files are processed locally by the conversion engines installed on your computer. No upload or account is required."))
        c.addSpacing(10); c.addWidget(QLabel("Conversion engines"))
        self.engine_status = QLabel(self.engine_text()); self.engine_status.setWordWrap(True); c.addWidget(self.engine_status)
        refresh = QPushButton("Refresh engine status"); refresh.setObjectName("secondary")
        refresh.clicked.connect(lambda: self.engine_status.setText(self.engine_text()))
        c.addWidget(refresh,0,Qt.AlignLeft)
        l.addWidget(card); l.addStretch()
        return w

    def engine_text(self):
        lo = "Available" if find_libreoffice() else "Not found — install LibreOffice for Office and TXT to PDF"
        return f"LibreOffice: {lo}\nPDF / DOCX / XLSX / PPTX / image engines are supplied by the Python packages in requirements.txt."

    def pick_file(self):
        path, _ = QFileDialog.getOpenFileName(self, "Choose a document", str(Path.home()),
            "Supported files (*.pdf *.docx *.xlsx *.xls *.pptx *.txt *.csv *.jpg *.jpeg *.png *.webp *.bmp *.tif *.tiff);;All files (*)")
        if not path: return
        self.source = Path(path)
        self.file_label.setText("✓")
        self.file_name.setText(self.source.name)
        self.file_detail.setText(f"{self.source.suffix.upper()}  ·  {self.source.stat().st_size/1024:.1f} KB")
        self.format_combo.clear()
        for fmt in SUPPORTED.get(self.source.suffix.lower(), []):
            self.format_combo.addItem(fmt.upper(), fmt)
        if self.format_combo.count() == 0:
            self.status.setText("This file type is not supported.")
        else:
            self.status.setText("File ready. Choose an output format.")

    def pick_output(self):
        path = QFileDialog.getExistingDirectory(self, "Choose output folder", self.output_edit.text())
        if path: self.output_edit.setText(path)

    def start_conversion(self):
        if not self.source or not self.source.exists():
            QMessageBox.warning(self, "Choose a file", "Please choose a source document first."); return
        if self.format_combo.count() == 0:
            QMessageBox.warning(self, "Unsupported format", "No supported output formats are available for this file."); return
        outdir = Path(self.output_edit.text()).expanduser()
        try: outdir.mkdir(parents=True, exist_ok=True)
        except Exception as e:
            QMessageBox.critical(self, "Output folder error", str(e)); return
        self.convert_btn.setEnabled(False); self.progress.show(); self.status.setText("Converting locally…")
        self.worker = ConvertWorker(str(self.source), self.format_combo.currentData(), str(outdir))
        self.worker.finished_ok.connect(self.conversion_done)
        self.worker.failed.connect(self.conversion_failed)
        self.worker.start()

    def closeEvent(self, event):
        if getattr(self, "worker", None) and self.worker.isRunning():
            self.status.setText("Please wait for the conversion to finish before closing.")
            event.ignore()

    def conversion_done(self, path):
        self.progress.hide(); self.convert_btn.setEnabled(True)
        self.status.setText(f"Completed: {Path(path).name}")
        self.history.append((Path(self.worker.src).name, Path(path).name, "Completed"))
        self.refresh_history()
        QMessageBox.information(self, "Conversion complete", f"Your converted file is ready:\n{path}")

    def conversion_failed(self, error):
        self.progress.hide(); self.convert_btn.setEnabled(True)
        self.status.setText("Conversion could not be completed.")
        self.history.append((Path(self.worker.src).name, "-", "Failed"))
        self.refresh_history()
        QMessageBox.critical(self, "Conversion failed", error.split("\n\n")[0])

    def refresh_history(self):
        self.history_table.setRowCount(len(self.history))
        for r, row in enumerate(reversed(self.history)):
            for c, value in enumerate(row):
                self.history_table.setItem(r,c,QTableWidgetItem(value))

    def apply_style(self):
        self.setStyleSheet("""
        QWidget { background:#F5F7FA; color:#17212B; font-family:'Segoe UI',Arial; font-size:13px; }
        #sidebar { background:#111C27; }
        #brand { color:#FFFFFF; font-size:19px; font-weight:800; }
        #subbrand { color:#91A1B2; font-size:9px; letter-spacing:1px; }
        #navigation { background:transparent; border:0; color:#B9C5D1; outline:0; }
        #navigation::item { padding:13px 12px; border-radius:8px; margin:3px 0; }
        #navigation::item:selected { background:#203746; color:#FFFFFF; }
        #offline { color:#9DDDD2; background:#1B303B; border-radius:9px; padding:12px; }
        #pageTitle { font-size:27px; font-weight:750; color:#17212B; }
        #pageDesc { color:#6C7886; font-size:14px; }
        #hero { background:#152B38; border-radius:16px; }
        #heroTitle { color:white; font-size:24px; font-weight:700; }
        #heroDesc { color:#C4D2DA; font-size:14px; }
        #primary { background:#087F75; color:white; border:0; border-radius:9px; padding:13px 19px; font-weight:700; }
        #primary:hover { background:#066D65; }
        #primary:disabled { background:#AAB8B8; }
        #secondary { background:white; color:#263746; border:1px solid #D8E0E7; border-radius:8px; padding:9px 14px; }
        #formatCard, #settingsCard { background:white; border:1px solid #E3E8EE; border-radius:12px; }
        #formatName { font-size:17px; font-weight:750; color:#087F75; }
        #formatDesc, #hint { color:#748190; font-size:12px; }
        #dropzone { background:white; border:2px dashed #B8C8D1; border-radius:14px; min-height:220px; }
        #dropPlus { color:#087F75; font-size:32px; font-weight:300; }
        #dropTitle { font-size:16px; font-weight:650; }
        #dropDesc { color:#788695; }
        QComboBox, QLineEdit { background:white; border:1px solid #D9E1E8; border-radius:8px; padding:10px; }
        QProgressBar { border:0; background:#E4EBEF; border-radius:4px; height:8px; text-align:center; }
        QProgressBar::chunk { background:#087F75; border-radius:4px; }
        QTableWidget { background:white; border:1px solid #E3E8EE; border-radius:10px; gridline-color:#EEF1F4; }
        QHeaderView::section { background:#EEF2F5; border:0; padding:10px; font-weight:700; }
        """)

def main():
    app = QApplication(sys.argv)
    app.setApplicationName(APP_NAME)
    win = MainWindow()
    win.show()
    sys.exit(app.exec())

if __name__ == "__main__":
    main()
