package com.novelhub.android.update

import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class ApkTest {
    @Test fun rejectWrongSignerPackageVersionAndChangedFile() {
        val file = File.createTempFile("package", ".apk")
        try {
            file.writeText("apk")
            val app = AppVersion(1, "v1", false)
            val spec = ApkSpec(2, 3, sha256(file.readBytes()))
            spec.verify(file, app, true, 2, true)
            fun reject(version: AppVersion = app, same: Boolean = true, code: Long = 2, signed: Boolean = true) {
                assertThrows(IllegalArgumentException::class.java) { spec.verify(file, version, same, code, signed) }
            }
            reject(same = false)
            reject(signed = false)
            reject(code = 3)
            reject(app.copy(code = 2))
            reject(app.copy(code = 3))
            reject(app.copy(debug = true))
            file.writeText("bad")
            reject()
            file.writeText("truncated")
            reject()
        } finally { file.delete() }
    }
}
