package com.androidharness.app.data.env

import com.androidharness.app.data.env.PhoneCommandRisk.CONTROL
import com.androidharness.app.data.env.PhoneCommandRisk.DESTRUCTIVE
import com.androidharness.app.data.env.PhoneCommandRisk.READ
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCommandRiskTest {
    private fun check(expected: PhoneCommandRisk, vararg commands: String) = commands.forEach {
        assertEquals(it, expected, PhoneCommandRisk.of(it))
    }

    @Test fun phoneStatusChecksNeedNoCard() = check(READ,
        "dumpsys battery",
        "dumpsys battery | grep level",
        "dumpsys meminfo 2>&1 | head -40",
        "getprop ro.build.version.release",
        "pm list packages -3",
        "cmd package list packages",
        "pm path com.example",
        "settings get global airplane_mode_on",
        "cat /sys/class/power_supply/battery/capacity",
        "cat /proc/meminfo; uptime",
        "wm size",
        "df -h /data 2>/dev/null",
        "cat /proc/meminfo",
        "ls /system/bin",
        "grep MemTotal /proc/meminfo",
        "dumpsys cpuinfo",
        "settings get global wifi_on",
    )

    @Test fun personalStateAsksOncePerChat() = check(CONTROL,
        // Per-process /proc is a window into other apps, root or not.
        "cat /proc/1/root/data/data/com.whatsapp/databases/msgstore.db",
        "cat /proc/1234/environ",
        "cat /proc/self/cmdline",
        "ls /proc/1/root/sdcard",
        "cat /proc/net/tcp",
        "cat /sys/kernel/debug/tracing/trace",
        // dumpsys services that name apps, networks, places or content.
        "dumpsys activity",
        "dumpsys window windows",
        "dumpsys notification",
        "dumpsys clipboard",
        "dumpsys location",
        "dumpsys wifi",
        "dumpsys usagestats",
        "dumpsys",
        "dumpsys meminfo com.whatsapp",
        // Whole-namespace settings dumps and identifier keys.
        "settings list secure",
        "settings list global",
        "settings get secure android_id",
        "getprop ro.serialno",
        "getprop",
        // Logs and screen capture carry personal activity.
        "logcat -d -t 100",
        "logcat -d *:E",
        "screencap -p /sdcard/s.png",
        "screenrecord /sdcard/v.mp4",
        // Relative paths: the privileged shell's cwd is not promised harmless.
        "cat notes.txt",
        "ls",
        "ls Download",
        "find . -name '*.db'",
        // sed execute/write commands and in-place edits.
        "sed -n 'e id' /system/build.prop",
        "sed 'w /sdcard/out' /system/build.prop",
        "sed -i 's/a/b/' /system/build.prop",
        "pm dump com.whatsapp",
        "date 010112002026.00",
    )

    @Test fun actingOnThePhoneAsksOncePerChat() = check(CONTROL,
        "input tap 540 1200",
        "am start -n com.example/.Main",
        "am force-stop com.example",
        "pm install -r /sdcard/app.apk",
        "settings put global adb_enabled 1",
        "screencap -p /sdcard/s.png",
        "uiautomator dump",
        "cat /sdcard/Download/notes.txt",
        "cat /data/data/com.whatsapp/databases/msgstore.db",
        "dumpsys battery set level 5",
        "dumpsys battery > /sdcard/out.txt",
        "getprop $(cat /sdcard/x)",
        "logcat -c",
        "wm size 1080x1920",
        "",
    )

    @Test fun scriptsAndInterpretersAskEveryTime() = check(DESTRUCTIVE,
        "sh /sdcard/script.sh",
        "bash /data/local/tmp/x.sh",
        "./script",
        "/sdcard/tools/run",
        "python3 /sdcard/x.py",
        "node /sdcard/server.js",
        "perl /sdcard/x.pl",
        "python3 -c \"import os; os.system('rm -rf /sdcard')\"",
        "node -e \"require('fs').rmSync('/sdcard/x')\"",
        "awk 'BEGIN{system(\"rm /sdcard/x\")}'",
        "awk -f /sdcard/prog.awk /proc/meminfo",
        "su -c \"pm uninstall com.example\"",
        "sudo -u root rm -rf /sdcard/x",
        "env FOO=1 rm /sdcard/x",
        "timeout 10 ./script",
        "echo $(rm /sdcard/x)",
        "sh -lc \"rm /sdcard/x\"",
        "eval rm /sdcard/x",
        "find /sdcard -exec python3 {} ;",
    )

    @Test fun irreversibleCommandsAskEveryTime() = check(DESTRUCTIVE,
        "pm uninstall com.example",
        "/system/bin/pm uninstall --user 0 com.example",
        "cmd package uninstall com.example",
        "pm clear com.example",
        "pm disable-user com.example",
        "rm -rf /sdcard/DCIM",
        "dumpsys battery; rm /sdcard/a",
        "reboot",
        "svc power shutdown",
        "settings delete secure lock_screen",
        "am broadcast -a android.intent.action.FACTORY_RESET",
        "find /sdcard -name '*.tmp' -delete",
        "find /sdcard -exec rm {} ;",
        "ls /sdcard | xargs rm",
        "busybox rm -rf /sdcard/x",
        "timeout 10 pm uninstall com.example",
        "sh -c \"pm uninstall com.example\"",
        "locksettings clear --old 1234",
    )

    @Test fun destructiveCardAllowsOnlyThatCommand() {
        val card = PhoneControlPreview.describe(DeviceBackend.SHIZUKU, "pm uninstall com.example", DESTRUCTIVE)
        assertTrue(card, card.startsWith("The agent wants to use Shizuku to uninstall an app."))
        assertTrue(card, card.contains("runs only this command"))
        assertTrue(card, card.endsWith("Command:\npm uninstall com.example"))
        val chat = PhoneControlPreview.describe(DeviceBackend.SHIZUKU, "input tap 1 1")
        assertTrue(chat, chat.contains("still ask every time"))
    }
}
