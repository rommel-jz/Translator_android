#!/usr/bin/env bash
# Linux 独立 Android 14 测试机。默认显示窗口，传 --headless 可在终端中运行。
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
lab="${YIBOX_LAB:-$HOME/tmp_pip/yibox-android-34}"
apk="$root/app/build/outputs/apk/debug/app-debug.apk"
avd=yibox_isolated
port=5584
server=5057

[[ -f "$apk" ]] || { echo '请先运行 ./gradlew assembleDebug' >&2; exit 1; }
[[ -r /dev/kvm && -w /dev/kvm ]] || { echo '当前用户无法访问 /dev/kvm' >&2; exit 1; }
export JAVA_HOME="${JAVA_HOME:-$HOME/dev-env/jdk-17}"
export ANDROID_HOME="$lab/sdk" ANDROID_SDK_ROOT="$lab/sdk"
export HOME="$lab/home" TMPDIR="$lab/tmp"
export ANDROID_USER_HOME="$HOME/.android" ANDROID_EMULATOR_HOME="$HOME/.android"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
export XDG_CACHE_HOME="$HOME/.cache" XDG_CONFIG_HOME="$HOME/.config"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ANDROID_ADB_SERVER_PORT="$server" ADB_SERVER_SOCKET="tcp:localhost:$server"
export ANDROID_SERIAL="emulator-$port"
unset http_proxy https_proxy all_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY
[[ -x "$ANDROID_HOME/emulator/emulator" ]] || { echo "请按 README 安装模拟器到 $ANDROID_HOME" >&2; exit 1; }
umask 077
mkdir -p "$ANDROID_AVD_HOME" "$TMPDIR"
if [[ ! -f "$ANDROID_AVD_HOME/$avd.ini" ]]; then
    echo no | avdmanager create avd -n "$avd" -k 'system-images;android-34;default;x86_64' -d pixel_3a
    sed -i -e 's/^disk.dataPartition.size=.*/disk.dataPartition.size=12G/' \
        -e 's/^hw.lcd.width=.*/hw.lcd.width=720/' -e 's/^hw.lcd.height=.*/hw.lcd.height=1600/' \
        -e 's/^hw.lcd.density=.*/hw.lcd.density=300/' "$ANDROID_AVD_HOME/$avd.avd/config.ini"
fi

# 不复用其他设备或已经启动的 ADB 服务。
if [[ -n "$(ss -H -ltn "sport = :$server or sport = :$port or sport = :$((port+1))")" ]]; then
    echo "测试端口 $server 或 $port/$((port+1)) 已占用" >&2
    exit 1
fi
args=()
if [[ ${1:-} == --headless || -z ${DISPLAY:-} && -z ${WAYLAND_DISPLAY:-} ]]; then
    args+=(-no-window)
fi
adb -P "$server" start-server
cleanup() {
    if [[ -n ${pid:-} ]] && kill -0 "$pid" 2>/dev/null; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" || true
    fi
    adb -P "$server" kill-server || true
}
trap cleanup EXIT
trap 'exit 130' INT TERM
emulator "@$avd" -port "$port" -no-snapshot -read-only -no-audio -no-boot-anim -no-metrics \
    -gpu swiftshader -memory 1536 -cores 2 -camera-back none -camera-front none \
    -dns-server 127.0.0.1 "${args[@]}" &
pid=$!
timeout 120 adb wait-for-device
for ((i=0; i<120; i++)); do
    kill -0 "$pid"
    [[ $(adb shell getprop sys.boot_completed) == 1 ]] && break
    sleep 1
done
[[ $(adb shell getprop sys.boot_completed) == 1 ]] || { echo '启动超时' >&2; exit 1; }
[[ $(adb emu avd name | head -n 1 | tr -d '\r') == "$avd" ]] || exit 1
adb shell 'cmd connectivity airplane-mode enable && svc wifi disable && svc data disable'
adb install -r "$apk"
adb shell am start -W -n com.rommel.translator/.MainActivity
echo "译盒已启动。调试命令为 adb -P $server -s $ANDROID_SERIAL shell。按 Ctrl+C 退出。"
wait "$pid"
