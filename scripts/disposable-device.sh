# Sourced by every device script. They uninstall TuckCue, clear its data, disable keyboards, change
# the clock and reboot, so they refuse to touch anything but an emulator the caller marked disposable.
require_disposable_device() {
    if [ "${TUCKCUE_DISPOSABLE_DEVICE:-}" != 1 ]; then
        echo "Refusing to run: set TUCKCUE_DISPOSABLE_DEVICE=1 to confirm the emulator holds nothing you need." >&2
        exit 2
    fi
    local serial qemu boot hardware
    serial=$(adb get-serialno 2>/dev/null | tr -d '\r')
    qemu=$(adb shell getprop ro.kernel.qemu | tr -d '\r')
    boot=$(adb shell getprop ro.boot.qemu | tr -d '\r')
    hardware=$(adb shell getprop ro.hardware | tr -d '\r')
    case "$serial" in emulator-*) ;; *)
        echo "Refusing to run: '$serial' is not an emulator. These checks delete app data." >&2
        exit 2 ;;
    esac
    if [ "$qemu" != 1 ] && [ "$boot" != 1 ] && [ "$hardware" != ranchu ] && [ "$hardware" != goldfish ]; then
        echo "Refusing to run: the device does not report itself as an emulator ($qemu/$boot/$hardware)." >&2
        exit 2
    fi
}
require_disposable_device
