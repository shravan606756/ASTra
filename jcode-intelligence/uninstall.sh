#!/usr/bin/env bash
set -e

echo "------------------------------------------------"
echo "ASTra CLI Uninstaller"
echo "------------------------------------------------"
echo

echo "Removing 'astra' command..."
REMOVED=0

SYSTEM_LINK="/usr/local/bin/astra"
USER_LINK="$HOME/.local/bin/astra"

if [ -L "$SYSTEM_LINK" ]; then
    if [ -w "$(dirname "$SYSTEM_LINK")" ]; then
        rm -f "$SYSTEM_LINK"
    elif command -v sudo >/dev/null 2>&1; then
        sudo rm -f "$SYSTEM_LINK"
    else
        echo "[ERROR] Cannot remove $SYSTEM_LINK: permission denied and sudo is unavailable."
        exit 1
    fi
    echo "[SUCCESS] Removed symlink: $SYSTEM_LINK"
    REMOVED=1
fi

if [ -L "$USER_LINK" ]; then
    rm -f "$USER_LINK"
    echo "[SUCCESS] Removed symlink: $USER_LINK"
    REMOVED=1
fi

if [ "$REMOVED" -eq 0 ]; then
    echo "[OK] No 'astra' symlink found in /usr/local/bin or $HOME/.local/bin."
fi

echo
echo "------------------------------------------------"
echo "Uninstallation Complete!"
echo "------------------------------------------------"
echo "The 'astra' command has been cleanly removed."
echo
