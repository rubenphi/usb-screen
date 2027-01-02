#!/usr/bin/env python3
import json
import os
import signal
import subprocess
import sys
import threading
from pathlib import Path

from PySide6.QtCore import QObject, Signal
from PySide6.QtGui import QAction, QIcon
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import (
    QApplication,
    QCheckBox,
    QComboBox,
    QFormLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QSystemTrayIcon,
    QTextEdit,
    QVBoxLayout,
    QWidget,
)

BASE_DIR = Path(__file__).resolve().parent.parent
SENDER_DIR = BASE_DIR / "linux-sender"
STREAM_SH = SENDER_DIR / "stream.sh"
BOOT_RUNNER = SENDER_DIR / "boot_runner.sh"
ICON_PATH = Path(__file__).resolve().parent / "usb-screen.svg"
ICON_DARK_PATH = Path(__file__).resolve().parent / "usb-screen-outline-dark.svg"
ICON_LIGHT_PATH = Path(__file__).resolve().parent / "usb-screen-outline-light.svg"
CONFIG_PATH = Path.home() / ".config" / "usb-screen" / "settings.json"
SERVICE_NAME = "usb-screen.service"
SERVICE_PATH = f"/etc/systemd/system/{SERVICE_NAME}"
SLEEP_HOOK_SRC = SENDER_DIR / "sleep_hook.sh"
SLEEP_HOOK_DST = "/usr/lib/systemd/system-sleep/usb-screen"
AUTOSTART_PATH = Path.home() / ".config" / "autostart" / "usb-screen.desktop"
UDEV_RULE_PATH = "/etc/udev/rules.d/99-usb-screen-aoa.rules"


class LogSignals(QObject):
    line = Signal(str)
    finished = Signal()
    woke_up = Signal()


class UsbScreenWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("USB Screen - Espejo USB sin ADB")
        self.icon = QIcon(str(ICON_PATH)) if ICON_PATH.exists() else QIcon.fromTheme("video-display")
        self.setWindowIcon(self.icon)
        self.resize(540, 520)

        self.proc = None
        self.force_quit = False
        self.tray_notified = False
        self.config = self.load_config()

        self.signals = LogSignals()
        self.signals.line.connect(self.append_log)
        self.signals.finished.connect(self.on_proc_finished)
        self.signals.woke_up.connect(self.on_system_wake)

        self.setStyleSheet("""
            QMainWindow, QWidget { background-color: #111827; color: #F3F4F6; font-size: 13px; }
            QGroupBox { border: 1px solid #374151; border-radius: 8px; margin-top: 10px; padding: 12px; font-weight: bold; color: #93C5FD; }
            QGroupBox::title { subcontrol-origin: margin; left: 10px; padding: 0 6px; }
            QComboBox, QTextEdit { background-color: #1F2937; border: 1px solid #374151; border-radius: 6px; padding: 6px; color: #F9FAFB; }
            QPushButton { background-color: #2563EB; border: none; border-radius: 8px; padding: 10px 16px; font-weight: bold; color: white; }
            QPushButton:hover { background-color: #1D4ED8; }
            QPushButton#stopBtn { background-color: #DC2626; }
            QPushButton#secBtn { background-color: #374151; font-weight: normal; }
            QCheckBox { spacing: 8px; color: #E5E7EB; font-weight: normal; }
        """)

        central = QWidget()
        self.setCentralWidget(central)
        layout = QVBoxLayout(central)
        layout.setSpacing(10)
        layout.setContentsMargins(18, 18, 18, 18)

        title = QLabel("USB Screen — Transmisión USB AOA (Sin ADB)")
        title.setStyleSheet("font-size: 17px; font-weight: bold; color: #60A5FA;")
        layout.addWidget(title)

        self.status_lbl = QLabel("Estado: Servicio del sistema activo" if self.is_service_active() else "Estado: Detenido")
        self.status_lbl.setStyleSheet("color: #9CA3AF;")
        layout.addWidget(self.status_lbl)

        form = QFormLayout()
        self.fps_combo = QComboBox()
        self.fps_combo.addItems(["60", "120", "30"])
        self.fps_combo.setCurrentText(self.config.get("fps", "60"))
        self.fps_combo.currentTextChanged.connect(lambda _: self.save_config())

        self.bitrate_combo = QComboBox()
        self.bitrate_combo.addItems(["25M", "40M", "15M"])
        self.bitrate_combo.setCurrentText(self.config.get("bitrate", "25M"))
        self.bitrate_combo.currentTextChanged.connect(lambda _: self.save_config())

        self.enc_combo = QComboBox()
        self.enc_combo.addItems(["vaapi", "software"])
        self.enc_combo.setCurrentText(self.config.get("encoder", "vaapi"))
        self.enc_combo.currentTextChanged.connect(lambda _: self.save_config())

        form.addRow("FPS:", self.fps_combo)
        form.addRow("Bitrate:", self.bitrate_combo)
        form.addRow("Codificador:", self.enc_combo)
        layout.addLayout(form)

        self.toggle_btn = QPushButton("Iniciar Transmisión (USB AOA)")
        self.toggle_btn.clicked.connect(self.toggle_stream)
        layout.addWidget(self.toggle_btn)

        # Sección de Configuración
        cfg_box = QGroupBox("Configuración")
        cfg_layout = QVBoxLayout(cfg_box)
        cfg_layout.setSpacing(8)

        self.bg_chk = QCheckBox("Permitir ejecución en segundo plano (minimizar a bandeja al cerrar)")
        self.bg_chk.setChecked(self.config.get("background_tray", True))
        self.bg_chk.toggled.connect(lambda _: self.save_config())
        cfg_layout.addWidget(self.bg_chk)

        boot_row = QHBoxLayout()
        boot_row.addWidget(QLabel("Arrancar automáticamente:"))
        self.boot_combo = QComboBox()
        self.boot_combo.addItems([
            "Desactivado",
            "Al iniciar sesión (en bandeja)",
            "Al encender el equipo (sin iniciar sesión)",
        ])
        self.boot_combo.setCurrentIndex(self.detect_boot_mode())
        self.boot_combo.currentIndexChanged.connect(self.on_boot_mode_changed)
        boot_row.addWidget(self.boot_combo, 1)
        cfg_layout.addLayout(boot_row)

        tray_row = QHBoxLayout()
        tray_row.addWidget(QLabel("Icono en bandeja:"))
        self.tray_icon_combo = QComboBox()
        self.tray_icon_combo.addItems([
            "Full Color",
            "Outline Dark",
            "Outline Light",
        ])
        self.tray_icon_combo.setCurrentText(self.config.get("tray_icon", "Full Color"))
        self.tray_icon_combo.currentTextChanged.connect(self.on_tray_icon_changed)
        tray_row.addWidget(self.tray_icon_combo, 1)
        cfg_layout.addLayout(tray_row)

        layout.addWidget(cfg_box)

        self.log_box = QTextEdit()
        self.log_box.setReadOnly(True)
        layout.addWidget(self.log_box)

        self.setup_tray()
        self.start_sleep_monitor()
        if "--minimized" not in sys.argv:
            self.ensure_udev_rule(quiet_if_ok=True)

    def load_config(self) -> dict:
        try:
            if CONFIG_PATH.exists():
                return json.loads(CONFIG_PATH.read_text())
        except Exception:
            pass
        return {}

    def save_config(self):
        data = {
            "fps": self.fps_combo.currentText(),
            "bitrate": self.bitrate_combo.currentText(),
            "encoder": self.enc_combo.currentText(),
            "background_tray": self.bg_chk.isChecked(),
            "tray_icon": self.tray_icon_combo.currentText(),
        }
        try:
            CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
            CONFIG_PATH.write_text(json.dumps(data, indent=2))
        except Exception:
            pass

    def get_tray_icon(self) -> QIcon:
        style = self.tray_icon_combo.currentText()
        path = {
            "Outline Dark": ICON_DARK_PATH,
            "Outline Light": ICON_LIGHT_PATH,
        }.get(style, ICON_PATH)
        return QIcon(str(path)) if path.exists() else self.icon

    def on_tray_icon_changed(self, _text: str):
        self.tray.setIcon(self.get_tray_icon())
        self.save_config()

    def setup_tray(self):
        self.tray = QSystemTrayIcon(self.get_tray_icon(), self)
        self.tray.setToolTip("USB Screen")

        menu = QMenu()
        self.act_show = QAction("Mostrar / Ocultar", self)
        self.act_show.triggered.connect(self.toggle_window_visibility)
        menu.addAction(self.act_show)

        self.act_stream = QAction("Iniciar Transmisión", self)
        self.act_stream.triggered.connect(self.toggle_stream)
        menu.addAction(self.act_stream)

        menu.addSeparator()
        act_quit = QAction("Salir", self)
        act_quit.triggered.connect(self.quit_completely)
        menu.addAction(act_quit)

        self.tray.setContextMenu(menu)
        self.tray.activated.connect(self.on_tray_activated)
        self.tray.show()

    def start_sleep_monitor(self):
        def monitor():
            try:
                p = subprocess.Popen(
                    [
                        "gdbus", "monitor", "--system",
                        "--dest", "org.freedesktop.login1",
                        "--object-path", "/org/freedesktop/login1",
                    ],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    text=True,
                )
                for line in p.stdout:
                    if "PrepareForSleep (false,)" in line:
                        self.signals.woke_up.emit()
            except Exception:
                pass

        threading.Thread(target=monitor, daemon=True).start()

    def on_system_wake(self):
        if self.proc and self.proc.poll() is None:
            self.append_log("Sistema reanudado tras suspensión: reiniciando transmisión...")
            self.stop_stream_process()
            self.toggle_stream()

    def on_tray_activated(self, reason):
        if reason in (QSystemTrayIcon.ActivationReason.Trigger, QSystemTrayIcon.ActivationReason.DoubleClick):
            self.toggle_window_visibility()

    def toggle_window_visibility(self):
        if self.isVisible():
            self.hide()
        else:
            self.show()
            self.raise_()
            self.activateWindow()

    def quit_completely(self):
        self.force_quit = True
        self.stop_stream_process()
        self.tray.hide()
        QApplication.quit()

    def append_log(self, text: str):
        self.log_box.append(text.rstrip())

    def stop_stream_process(self):
        if self.proc and self.proc.poll() is None:
            try:
                pgid = os.getpgid(self.proc.pid)
                os.killpg(pgid, signal.SIGTERM)
                try:
                    self.proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    os.killpg(pgid, signal.SIGKILL)
                    self.proc.wait(timeout=1)
            except ProcessLookupError:
                pass
        self.proc = None

    def toggle_stream(self):
        if self.proc and self.proc.poll() is None:
            self.stop_stream_process()
            self.on_proc_finished()
            return

        if self.is_service_active():
            r = subprocess.run(["pkexec", "systemctl", "stop", SERVICE_NAME], capture_output=True, text=True)
            if r.returncode != 0:
                QMessageBox.warning(
                    self,
                    "Servicio activo",
                    "El servicio usb-screen.service ya está corriendo en segundo plano y ocupa los puertos.\n"
                    "Detén el servicio primero para iniciar desde la ventana."
                )
                return
            self.append_log("Servicio en segundo plano detenido para iniciar sesión manual.")

        if not self.ensure_udev_rule(quiet_if_ok=True):
            return

        cmd = [
            str(STREAM_SH),
            f"--{self.enc_combo.currentText()}",
            "--fps", self.fps_combo.currentText(),
            "--bitrate", self.bitrate_combo.currentText(),
        ]
        self.proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
            start_new_session=True,
        )

        def reader(p):
            try:
                for line in p.stdout:
                    self.signals.line.emit(line)
            except Exception:
                pass
            finally:
                p.wait()
                self.signals.finished.emit()

        threading.Thread(target=reader, args=(self.proc,), daemon=True).start()

        self.toggle_btn.setText("Detener Transmisión")
        self.toggle_btn.setObjectName("stopBtn")
        self.toggle_btn.style().unpolish(self.toggle_btn)
        self.toggle_btn.style().polish(self.toggle_btn)
        self.act_stream.setText("Detener Transmisión")
        self.status_lbl.setText("Estado: Activo / Esperando tablet por USB AOA...")

    def on_proc_finished(self):
        self.toggle_btn.setText("Iniciar Transmisión (USB AOA)")
        self.toggle_btn.setObjectName("")
        self.toggle_btn.style().unpolish(self.toggle_btn)
        self.toggle_btn.style().polish(self.toggle_btn)
        self.act_stream.setText("Iniciar Transmisión")
        self.status_lbl.setText("Estado: Detenido")

    def is_service_enabled(self) -> bool:
        r = subprocess.run(["systemctl", "is-enabled", SERVICE_NAME], capture_output=True, text=True)
        return r.returncode == 0

    def is_service_active(self) -> bool:
        r = subprocess.run(["systemctl", "is-active", "--quiet", SERVICE_NAME])
        return r.returncode == 0

    def detect_boot_mode(self) -> int:
        if self.is_service_enabled():
            return 2
        if AUTOSTART_PATH.exists():
            return 1
        return 0

    def set_user_autostart(self, enabled: bool):
        if enabled:
            AUTOSTART_PATH.parent.mkdir(parents=True, exist_ok=True)
            desktop = (
                "[Desktop Entry]\n"
                "Type=Application\n"
                "Name=USB Screen\n"
                f"Exec=python3 {Path(__file__).resolve()} --minimized\n"
                f"Icon={ICON_PATH}\n"
                "Terminal=false\n"
                "X-GNOME-Autostart-enabled=true\n"
            )
            AUTOSTART_PATH.write_text(desktop)
        else:
            if AUTOSTART_PATH.exists():
                AUTOSTART_PATH.unlink()

    def on_boot_mode_changed(self, idx: int):
        prev_idx = self.detect_boot_mode()
        if idx == 0:
            self.set_user_autostart(False)
            if self.is_service_enabled():
                cmd = (
                    f"systemctl disable --now {SERVICE_NAME} 2>/dev/null || true; "
                    f"rm -f {SERVICE_PATH} {SLEEP_HOOK_DST} && systemctl daemon-reload"
                )
                r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
                if r.returncode != 0:
                    self.boot_combo.blockSignals(True)
                    self.boot_combo.setCurrentIndex(prev_idx)
                    self.boot_combo.blockSignals(False)
                    QMessageBox.warning(self, "Error", f"No se pudo deshabilitar el servicio:\n{r.stderr}")
                    return
            self.append_log("Arranque automático desactivado.")
        elif idx == 1:
            if self.is_service_enabled():
                cmd = (
                    f"systemctl disable --now {SERVICE_NAME} 2>/dev/null || true; "
                    f"rm -f {SERVICE_PATH} {SLEEP_HOOK_DST} && systemctl daemon-reload"
                )
                r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
                if r.returncode != 0:
                    self.boot_combo.blockSignals(True)
                    self.boot_combo.setCurrentIndex(prev_idx)
                    self.boot_combo.blockSignals(False)
                    QMessageBox.warning(self, "Error", f"No se pudo deshabilitar el servicio previo:\n{r.stderr}")
                    return
            self.set_user_autostart(True)
            self.append_log("Arranque automático configurado al iniciar sesión (en bandeja).")
        elif idx == 2:
            self.set_user_autostart(False)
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
                f"chmod +x {BOOT_RUNNER} {SLEEP_HOOK_SRC} && "
                f"cp {SLEEP_HOOK_SRC} {SLEEP_HOOK_DST} && chmod +x {SLEEP_HOOK_DST} && "
                f"printf '%s' {subprocess.list2cmdline([unit])} > {SERVICE_PATH} && "
                f"systemctl daemon-reload && systemctl enable --now {SERVICE_NAME}"
            )
            r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
            if r.returncode == 0:
                self.append_log("Servicio de arranque habilitado al encender el equipo (sin iniciar sesión).")
            else:
                self.boot_combo.blockSignals(True)
                self.boot_combo.setCurrentIndex(prev_idx)
                self.boot_combo.blockSignals(False)
                QMessageBox.warning(self, "Error", f"No se pudo habilitar el servicio:\n{r.stderr}")

    def udev_rule_content(self) -> str:
        return (
            'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", MODE="0666", TAG+="uaccess"\n'
            'SUBSYSTEM=="usb", ENV{DEVTYPE}=="usb_device", ATTR{bDeviceClass}=="00", MODE="0666", TAG+="uaccess"\n'
        )

    def ensure_udev_rule(self, quiet_if_ok: bool = True) -> bool:
        expected = self.udev_rule_content()
        p = Path(UDEV_RULE_PATH)
        try:
            if p.exists() and p.read_text() == expected:
                return True
        except Exception:
            pass

        cmd = (
            f"printf '%s' {subprocess.list2cmdline([expected])} > {UDEV_RULE_PATH} && "
            "udevadm control --reload-rules && udevadm trigger --subsystem-match=usb --attr-match=bDeviceClass=00"
        )
        r = subprocess.run(["pkexec", "bash", "-c", cmd], capture_output=True, text=True)
        if r.returncode == 0:
            self.append_log("Permisos USB (udev) configurados automáticamente.")
            return True
        if not quiet_if_ok:
            QMessageBox.warning(self, "Error", f"No se pudieron configurar los permisos USB:\n{r.stderr}")
        return False

    def closeEvent(self, event):
        if not self.force_quit and self.bg_chk.isChecked() and QSystemTrayIcon.isSystemTrayAvailable():
            event.ignore()
            self.hide()
            if not self.tray_notified:
                self.tray_notified = True
                self.tray.showMessage(
                    "USB Screen",
                    "La aplicación sigue en segundo plano en la bandeja del sistema.",
                    QSystemTrayIcon.MessageIcon.Information,
                    2500,
                )
        else:
            self.stop_stream_process()
            self.tray.hide()
            event.accept()


if __name__ == "__main__":
    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)

    srv_name = "usb-screen-gui-single-instance"
    probe = QLocalSocket()
    probe.connectToServer(srv_name)
    if probe.waitForConnected(300):
        probe.write(b"SHOW\n")
        probe.flush()
        probe.waitForBytesWritten(300)
        probe.disconnectFromServer()
        sys.exit(0)

    QLocalServer.removeServer(srv_name)
    win = UsbScreenWindow()

    local_srv = QLocalServer(win)
    local_srv.listen(srv_name)

    def on_new_conn():
        sock = local_srv.nextPendingConnection()
        if sock:
            sock.waitForReadyRead(200)
            sock.close()
        win.show()
        win.raise_()
        win.activateWindow()

    local_srv.newConnection.connect(on_new_conn)

    if "--minimized" in sys.argv:
        win.toggle_stream()
    else:
        win.show()
    sys.exit(app.exec())
