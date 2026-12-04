#!/usr/bin/env bash
set -e

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"

echo "------------------------------------------------"
echo "ASTra CLI Installer"
echo "------------------------------------------------"
echo

echo "[1/3] Checking for Java 21+..."
if ! command -v java >/dev/null 2>&1; then
    echo "[ERROR] Java is not installed or not in your PATH."
    echo "Please install Java 21 or newer and try again."
    exit 1
fi

JAVA_VERSION_RAW="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
JAVA_MAJOR="${JAVA_VERSION_RAW%%.*}"
if [ "$JAVA_MAJOR" = "1" ]; then
    JAVA_MAJOR="$(printf '%s' "$JAVA_VERSION_RAW" | cut -d. -f2)"
fi
JAVA_MAJOR="${JAVA_MAJOR%%[-+]*}"

if ! [[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || [ "$JAVA_MAJOR" -lt 21 ]; then
    echo "[ERROR] Java 21 or newer is required (detected: ${JAVA_VERSION_RAW:-unknown})."
    echo "Please install Java 21 or newer and try again."
    exit 1
fi
echo "[OK] Java ${JAVA_VERSION_RAW} detected."
echo

echo "[2/3] Checking for Maven Wrapper and launcher..."
if [ ! -f "$SCRIPT_DIR/mvnw" ]; then
    echo "[ERROR] mvnw not found in $SCRIPT_DIR"
    echo "Please run this script from the jcode-intelligence directory."
    exit 1
fi
if [ ! -f "$SCRIPT_DIR/astra.sh" ]; then
    echo "[ERROR] astra.sh not found in $SCRIPT_DIR"
    exit 1
fi

chmod +x "$SCRIPT_DIR/mvnw" "$SCRIPT_DIR/astra.sh"
if [ -f "$SCRIPT_DIR/../astra.sh" ]; then
    chmod +x "$SCRIPT_DIR/../astra.sh"
fi
echo "[OK] Maven Wrapper and astra.sh are ready and executable."
echo

echo "[3/3] Installing global 'astra' command..."
TARGET_SCRIPT="$SCRIPT_DIR/astra.sh"
SYSTEM_BIN="/usr/local/bin"
USER_BIN="$HOME/.local/bin"
INSTALLED_LINK=""

if [ -d "$SYSTEM_BIN" ] && [ -w "$SYSTEM_BIN" ]; then
    ln -sf "$TARGET_SCRIPT" "$SYSTEM_BIN/astra"
    INSTALLED_LINK="$SYSTEM_BIN/astra"
elif [ -d "$SYSTEM_BIN" ] && command -v sudo >/dev/null 2>&1; then
    echo "Attempting to symlink into $SYSTEM_BIN/astra (may prompt for sudo)..."
    if sudo ln -sf "$TARGET_SCRIPT" "$SYSTEM_BIN/astra"; then
        INSTALLED_LINK="$SYSTEM_BIN/astra"
    else
        echo "[INFO] Could not write to $SYSTEM_BIN; falling back to $USER_BIN."
    fi
fi

if [ -z "$INSTALLED_LINK" ]; then
    mkdir -p "$USER_BIN"
    ln -sf "$TARGET_SCRIPT" "$USER_BIN/astra"
    INSTALLED_LINK="$USER_BIN/astra"
fi

echo "[SUCCESS] Symlinked $INSTALLED_LINK -> $TARGET_SCRIPT"

INSTALL_DIR="$(dirname "$INSTALLED_LINK")"
case ":$PATH:" in
    *":$INSTALL_DIR:"*) ;;
    *)
        echo
        echo "[WARNING] $INSTALL_DIR is not currently in your PATH."
        echo "Add the following line to your shell profile (e.g. ~/.bashrc or ~/.zshrc):"
        echo "  export PATH=\"$INSTALL_DIR:\$PATH\""
        ;;
esac

echo
echo "------------------------------------------------"
echo "Installation Complete!"
echo "------------------------------------------------"
echo "You can now run 'astra' from anywhere (once $INSTALL_DIR is in your PATH)."
echo
