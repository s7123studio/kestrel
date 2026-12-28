# Upgrade-safe Kestrel OS environment drop-in (survives Debian & KDE Plasma apt upgrades)
export XDG_CONFIG_DIRS="/etc/xdg/kestrel:/etc/xdg"
export XDG_DATA_DIRS="/usr/share/kestrel:/usr/local/share:/usr/share"
export QT_QPA_PLATFORMTHEME="kde"
export GTK_THEME="Breeze-Dark"
export QT_LOGGING_RULES="*.debug=false;qt.qpa.*=false;kf.*=false"
