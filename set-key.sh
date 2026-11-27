#!/usr/bin/env bash
# Put a translator key into the app's private storage on the TV.
#
# The key is never passed as an argument -- arguments land in shell history and
# are visible in `ps` -- and never written to a file on either side: it is piped
# over adb straight into files/azure_key or files/deepl_key, which only the app
# can read. With an Azure key on the TV the app uses Azure, otherwise DeepL.
#
#   ./set-key.sh --azure               Azure Translator: prompts for key, then region
#   ./set-key.sh                       DeepL: prompt (nothing echoes)
#   ./set-key.sh --file ~/deepl.txt    (with --azure: key on line 1, region on line 2)
#   pass show deepl | ./set-key.sh --stdin
#   ./set-key.sh --show                what the TV has now, masked
#   ./set-key.sh --azure --remove      go back to DeepL
#
# Uses the only connected adb device, or TV_ADDR=192.168.0.50:5555 to connect
# to one over the network first. Needs the debug build (`run-as`), as built by
# ./gradlew assembleDebug.

set -euo pipefail

PKG="de.dualsub.overlay"
MODE="prompt"
KEYFILE=""
AZURE=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --azure) AZURE=1; shift ;;
        --remove) MODE="remove"; shift ;;
        --file) MODE="file"; KEYFILE="${2:-}"; shift 2 ;;
        --stdin) MODE="stdin"; shift ;;
        --show) MODE="show"; shift ;;
        -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done

ADB=(adb)
if [[ -n "${TV_ADDR:-}" ]]; then
    # adb waits a long time for a TV that is off; give up after 10 s.
    if command -v timeout >/dev/null; then
        timeout 10 adb connect "$TV_ADDR" >/dev/null 2>&1 || true
    else
        adb connect "$TV_ADDR" >/dev/null 2>&1 || true
    fi
    ADB=(adb -s "$TV_ADDR")
fi
if ! "${ADB[@]}" get-state </dev/null >/dev/null 2>&1; then
    echo "error: no adb device (connect one, or set TV_ADDR=ip:5555)" >&2
    exit 1
fi
if ! "${ADB[@]}" shell "run-as $PKG true" </dev/null >/dev/null 2>&1; then
    echo "error: $PKG is not installed as a debug build on this device" >&2
    exit 1
fi

mask() {
    local k="$1"
    if [[ ${#k} -le 10 ]]; then echo "***"; else echo "${k:0:4}...${k: -3} (${#k} chars)"; fi
}

# Line $2 (default 1) of files/$1 on the TV.
current() {
    "${ADB[@]}" shell "run-as $PKG cat files/$1 2>/dev/null" </dev/null | sed -n "${2:-1}p" | tr -d '\r\n' || true
}

if [[ "$MODE" == "show" ]]; then
    a=$(current azure_key); d=$(current deepl_key)
    if [[ -n "$a" ]]; then echo "Azure: $(mask "$a"), region $(current azure_key 2)  (in use)"; fi
    if [[ -n "$d" ]]; then echo "DeepL: $(mask "$d")$([[ -n "$a" ]] && echo '  (unused while an Azure key is set)')"; fi
    if [[ -z "$a$d" ]]; then echo "no key on the TV yet"; fi
    exit 0
fi

if [[ "$MODE" == "remove" ]]; then
    [[ $AZURE == 1 ]] || { echo "error: --remove only works with --azure" >&2; exit 2; }
    "${ADB[@]}" shell "run-as $PKG rm -f files/azure_key"
    echo "Azure key removed; the app will use DeepL. Turn the overlay off and on again."
    exit 0
fi

region=""
case "$MODE" in
    prompt) read -r -s -p "$([[ $AZURE == 1 ]] && echo 'Azure Translator key' || echo 'DeepL API key'): " key; echo
            [[ $AZURE == 1 ]] && read -r -p "Azure region (e.g. westeurope): " region ;;
    file) [[ -r "$KEYFILE" ]] || { echo "error: cannot read $KEYFILE" >&2; exit 1; }
          key=$(sed -n 1p "$KEYFILE"); region=$(sed -n 2p "$KEYFILE") ;;
    stdin) key=$(head -n1); [[ $AZURE == 1 ]] && read -r region ;;
esac
key=$(printf '%s' "$key" | tr -d '[:space:]')
region=$(printf '%s' "$region" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')

if [[ -z "$key" ]]; then
    echo "error: empty key" >&2
    exit 1
fi
if [[ $AZURE == 1 ]]; then
    if [[ ! "$key" =~ ^[A-Za-z0-9]+$ ]]; then
        echo "error: that does not look like an Azure key (letters and digits only)" >&2
        exit 1
    fi
    if [[ ! "$region" =~ ^[a-z0-9]+$ ]]; then
        echo "error: need the resource's region, e.g. westeurope (Keys and Endpoint page)" >&2
        exit 1
    fi
    printf '%s\n%s\n' "$key" "$region" | "${ADB[@]}" shell "run-as $PKG sh -c 'mkdir -p files && cat > files/azure_key'"
    stored=$(current azure_key); stored_region=$(current azure_key 2)
    if [[ "$stored" != "$key" || "$stored_region" != "$region" ]]; then
        echo "error: the key on the TV does not match what was sent" >&2
        exit 1
    fi
    echo "stored: Azure $(mask "$stored"), region $stored_region"
else
    if [[ ! "$key" =~ ^[A-Za-z0-9:-]+$ ]]; then
        echo "error: that does not look like a DeepL key (letters, digits, '-' and ':' only)" >&2
        exit 1
    fi
    printf '%s' "$key" | "${ADB[@]}" shell "run-as $PKG sh -c 'mkdir -p files && cat > files/deepl_key'"
    stored=$(current deepl_key)
    if [[ "$stored" != "$key" ]]; then
        echo "error: the key on the TV does not match what was sent" >&2
        exit 1
    fi
    echo "stored: DeepL $(mask "$stored")$([[ "$key" == *:fx ]] && echo ', free-tier key')"
fi
echo "It is read when the overlay starts: turn it off and on again in the app if it is running."
