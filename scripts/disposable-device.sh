# Sourced by every device script. They uninstall TuckCue, clear its data, disable keyboards, change
# the clock and reboot, so they refuse to touch anything but an emulator the caller marked disposable.
require_disposable_device() {
    if [ "${TUCKCUE_DISPOSABLE_DEVICE:-}" != 1 ]; then
        echo "Refusing to run: set TUCKCUE_DISPOSABLE_DEVICE=1 to confirm the emulator holds nothing you need." >&2
        exit 2
    fi
    local serial props
    serial=$(adb get-serialno 2>/dev/null | tr -d '\r')
    props=$(adb shell 'getprop ro.kernel.qemu; getprop ro.boot.qemu; getprop ro.hardware' | tr -d '\r' | tr '\n' ' ')
    case "$serial" in emulator-*) ;; *)
        echo "Refusing to run: '$serial' is not an emulator. These checks delete app data." >&2
        exit 2 ;;
    esac
    case "$props" in *1*|*ranchu*|*goldfish*) ;; *)
        echo "Refusing to run: the device does not report itself as an emulator ($props)." >&2
        exit 2 ;;
    esac
}
require_disposable_device
