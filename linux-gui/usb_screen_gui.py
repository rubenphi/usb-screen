#!/usr/bin/env python3
import os
import subprocess
import sys
from pathlib import Path

from PySide6.QtCore import QProcess, Qt
from PySide6.QtGui import QIcon
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QFormLayout,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QMessageBox,
    QPushButton,
    QTextEdit,
    QVBoxLayout,
    QWidget,
)

BASE_DIR = Path(__file__).resolve().parent.parent
SENDER_DIR = BASE_DIR / "linux-sender"
STREAM_SH = SENDER_DIR / "stream.sh"
BOOT_RUNNER = SENDER_DIR / "boot_runner.sh"
ICON_PATH = Path(__file__).resolve().parent / "usb-screen.svg"
SERVICE_NAME = "usb-screen.service"
SERVICE_PATH = f"/etc/systemd/system/{SERVICE_NAME}"
UDEV_RULE_PATH = "/etc/udev/rules.d/99-usb-screen-aoa.rules"


class UsbScreenWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("USB Screen - Espejo USB sin ADB")
        if ICON_PATH.exists():
            self.setWindowIcon(QIcon(str(ICON_PATH)))
        self.resize(520, 440)

        self.proc = None
        self.setStyleSheet("""
            QMainWindow, QWidget { background-color: #111827; color: #F3F4F6; font-size: 13px; }
            QComboBox, QTextEdit { background-color: #1F2937; border: 1px solid #374151; border-radius: 6px; padding: 6px; color: #F9FAFB; }
            QPushButton { background-color: #2563EB; border: none; border-radius: 8px; padding: 10px 16px; font-weight: bold; color: white; }
            QPushButton:hover { background-color: #1D4ED8; }
            QPushButton#stopBtn { background-color: #DC2626; }
            QPushButton#secBtn { background-color: #374151; font-weight: normal; }
            QCheckBox { spacing: 8px; font-weight: bold; color: #93C5FD; }
        """)

        central = QWidget()
        self.setCentralWidget(central)
        layout = QVBoxLayout(central)
        layout.setSpacing(12)
        layout.setContentsMargins(18, 18, 18, 18)

        title = QLabel("USB Screen — Transmisión USB AOA (Sin ADB)")
        title.setStyleSheet("font-size: 17px; font-weight: bold; color: #60A5FA;")
        layout.addWidget(title)

        self.status_lbl = QLabel("Estado: Detenido")
        self.status_lbl.setStyleSheet("color: #9CA3AF;")
        layout.addWidget(self.status_lbl)

        form = QFormLayout()
        self.fps_combo = QComboBox()
        self.fps_combo.addItems(["60", "120", "30"])
        self.bitrate_combo = QComboBox()
        self.bitrate_combo.addItems(["25M", "40M", "15M"])
        self.enc_combo = QComboBox()
        self.enc_combo.addItems(["vaapi", "software"])

        form.addRow("FPS:", self.fps_combo)
        form.addRow("Bitrate:", self.bitrate_combo)
        form.addRow("Codificador:", self.enc_combo)
        layout.addLayout(form)

        btn_row = QHBoxLayout()
        self.toggle_btn = QPushButton("Iniciar Transmisión (USB AOA)")
        self.toggle_btn.clicked.connect(self.toggle_stream)
        btn_row.addWidget(self.toggle_btn)

        self.udev_btn = QPushButton("Permisos USB (udev)")
        self.udev_btn.setObjectName("secBtn")
        self.udev_btn.clicked.connect(self.install_udev_rule)
        btn_row.addWidget(self.udev_btn)
        layout.addLayout(btn_row)

        self.boot_chk = QCheckBox("Arrancar con el sistema (incluso sin iniciar sesión)")
        self.boot_chk.setChecked(self.is_service_enabled())
        self.boot_chk.toggled.connect(self.on_boot_toggled)
        layout.addWidget(self.boot_chk)

        self.log_box = QTextEdit()
        self.log_box.setReadOnly(True)
        layout.addWidget(self.log_box)

    def append_log(self, text: str):
        self.log_box.append(text.rstrip())

    def toggle_stream(self):
        if self.proc and self.proc.state() != QProcess.ProcessState.NotRunning:
            self.proc.terminate()
            if not self.proc.waitForFinished(2000):
                self.proc.kill()
            self.proc = None
            self.toggle_btn.setText("Iniciar Transmisión (USB AOA)")
            self.toggle_btn.setObjectName("")
            self.toggle_btn.style().unpolish(self.toggle_btn)
            self.toggle_btn.style().polish(self.toggle_btn)
            self.status_lbl.setText("Estado: Detenido")
            return

        self.proc = QProcess(self)
        self.proc.setProcessChannelMode(QProcess.ProcessChannelMode.MergedChannels)
        self.proc.readyReadStandardOutput.connect(
            lambda: self.append_log(bytes(self.proc.readAllStandardOutput()).decode(errors="replace"))
        )
        self.proc.finished.connect(self.on_proc_finished)

        args = [
            "--aoa",
            f"--{self.enc_combo.currentText()}",
            "--fps", self.fps_combo.currentText(),
            "--bitrate", self.bitrate_combo.currentText(),
        ]
        self.proc.start(str(STREAM_SH), args)
        self.toggle_btn.setText("Detener Transmisión")
        self.toggle_btn.setObjectName("stopBtn")
        self.toggle_btn.style().unpolish(self.toggle_btn)
        self.toggle_btn.style().polish(self.toggle_btn)
        self.status_lbl.setText("Estado: Activo / Esperando tablet por USB AOA...")

    def on_proc_finished(self):
        self.toggle_btn.setText("Iniciar Transmisión (USB AOA)")
        self.toggle_btn.setObjectName("")
        self.toggle_btn.style().unpolish(self.toggle_btn)
        self.toggle_btn.style().polish(self.toggle_btn)
        self.status_lbl.setText("Estado: Detenido")

    def is_service_enabled(self) -> bool:
        r = subprocess.run(["systemctl", "is-enabled", SERVICE_NAME], capture_output=True, text=True)
        return r.returncode == 0

    def install_udev_rule(self):
        rule = (
            'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", MODE="0666", TAG+="uaccess"\n'
            'SUBSYSTEM=="usb", ENV{DEVTYPE}=="usb_device", ATTR{bDeviceClass}=="00", MODE="0666", TAG+="uaccess"\n'
        )
        cmd = (
            f"printf '%s' {subprocess.list2cmdline([rule])} > {UDEV_RULE_PATH} && "
            "udevadm control --reload-rules && udevadm trigger --subsystem-match=usb --attr-match=bDeviceClass=00"
        )
        r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
        if r.returncode == 0:
            QMessageBox.information(self, "USB udev", "Regla USB instalada correctamente. Reconecta el cable si ya estaba enchufado.")
        else:
            QMessageBox.warning(self, "Error", f"No se pudo instalar la regla udev:\n{r.stderr}")

    def on_boot_toggled(self, checked: bool):
        if checked:
            unit = f"""[Unit]
Description=USB Screen AOA Mirroring Daemon
After=display-manager.service systemd-user-sessions.service
Wants=display-manager.service

[Service]
Type=simple
ExecStart={BOOT_RUNNER}
Restart=always
RestartSec=3

[Install]
WantedBy=graphical.target
"""
            cmd = (
                f"chmod +x {BOOT_RUNNER} && "
                f"printf '%s' {subprocess.list2cmdline([unit])} > {SERVICE_PATH} && "
                f"systemctl daemon-reload && systemctl enable --now {SERVICE_NAME}"
            )
            r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
            if r.returncode == 0:
                self.append_log("Servicio de arranque automático habilitado (incluso antes de iniciar sesión).")
            else:
                self.boot_chk.blockSignals(True)
                self.boot_chk.setChecked(False)
                self.boot_chk.blockSignals(False)
                QMessageBox.warning(self, "Error", f"No se pudo habilitar el servicio:\n{r.stderr}")
        else:
            cmd = (
                f"systemctl disable --now {SERVICE_NAME} 2>/dev/null || true; "
                f"rm -f {SERVICE_PATH} && systemctl daemon-reload"
            )
            r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
            if r.returncode == 0:
                self.append_log("Servicio de arranque automático deshabilitado.")
            else:
                self.boot_chk.blockSignals(True)
                self.boot_chk.setChecked(True)
                self.boot_chk.blockSignals(False)
                QMessageBox.warning(self, "Error", f"No se pudo deshabilitar el servicio:\n{r.stderr}")

    def closeEvent(self, event):
        if self.proc and self.proc.state() != QProcess.ProcessState.NotRunning:
            self.proc.terminate()
            self.proc.waitForFinished(1500)
        event.accept()


if __name__ == "__main__":
    app = QApplication(sys.argv)
    win = UsbScreenWindow()
    win.show()
    sys.exit(app.exec())
