package com.androidharness.app.data.env

import org.junit.Assert.*
import org.junit.Test

class ProtectedPathsTest {
    @Test fun otherAppPrivateDataIsProtected() {
        assertTrue(ProtectedPaths.isProtected("/data/data/com.example.app/databases/x.db"))
        assertTrue(ProtectedPaths.isProtected("/data/user/0/com.example.app/files"))
        assertTrue(ProtectedPaths.isProtected("/data/user_de/10/com.example.app"))
        assertTrue(ProtectedPaths.isProtected("/data/system/packages.xml"))
        assertTrue(ProtectedPaths.isProtected("/data/data"))
        assertTrue(ProtectedPaths.isProtected("/data/user/0"))
    }

    @Test fun ownAndSharedPathsAreNotProtected() {
        assertFalse(ProtectedPaths.isProtected("/data/data/com.androidharness.app2/files/x"))
        assertFalse(ProtectedPaths.isProtected("/data/user/0/com.androidharness.app2"))
        assertFalse(ProtectedPaths.isProtected("/sdcard/Download/x.db"))
        assertFalse(ProtectedPaths.isProtected("/data/local/tmp/x"))
        assertFalse(ProtectedPaths.isProtected("relative/path"))
    }

    @Test fun commandReferences() {
        assertTrue(ProtectedPaths.references("ls /data/data/com.example.app"))
        assertTrue(ProtectedPaths.references("cd /data/user/0/com.example.app && ls"))
        assertTrue(ProtectedPaths.references("cat '/data/system/users/0/settings.xml'"))
        assertTrue(ProtectedPaths.references("ls /data/data"))
        assertTrue(ProtectedPaths.references("ls /proc/1/root/data/user/0/com.ai.assistance.operit/files/objectbox"))
        assertTrue(ProtectedPaths.isProtected("/proc/1/root/data/user/0/com.example.app/files/data.mdb"))
        assertFalse(ProtectedPaths.references("ls /data/data/com.androidharness.app2/files"))
        assertFalse(ProtectedPaths.references("ls /sdcard/Download && cat notes.txt"))
        assertFalse(ProtectedPaths.references(null))
        assertFalse(ProtectedPaths.references(""))
    }
}
