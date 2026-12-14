package com.exmikupro.mio.sdk

import com.intellij.openapi.util.SystemInfoRt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class MioSdkExecutableProbeTest {
    @Test
    fun `reads clean self-hosted version and detects separator and embedded library`() {
        assumeFalse(SystemInfoRt.isWindows)
        withCli("mio v2.2.0-dev (pure Mio Native AOT; development candidate)", embedded = true, separator = true) { executable ->
            val result = MioSdkExecutableProbe.inspect(executable)
            assertTrue(result.message, result.isAvailable)
            assertEquals("2.2.0-dev", result.version)
            assertTrue(result.supportsProgramArguments)
            assertTrue(result.requiresProgramArgumentSeparator)
            assertTrue(result.hasEmbeddedBunko)
        }
    }

    @Test
    fun `does not mistake adjacent Bunko for embedded Bunko and supports legacy arguments`() {
        assumeFalse(SystemInfoRt.isWindows)
        withCli("Mio 2.1.0-rc.1", embedded = false, separator = false) { executable ->
            Files.createDirectories(executable.parent.parent.resolve("bunko/kiso/math"))
            val result = MioSdkExecutableProbe.inspect(executable)
            assertTrue(result.message, result.isAvailable)
            assertEquals("2.1.0-rc.1", result.version)
            assertTrue(result.supportsProgramArguments)
            assertFalse(result.requiresProgramArgumentSeparator)
            assertFalse(result.hasEmbeddedBunko)
        }
    }

    private fun withCli(banner: String, embedded: Boolean, separator: Boolean, test: (Path) -> Unit) {
        val directory = Files.createTempDirectory("mio-sdk-probe-test-")
        try {
            val executable = Files.createDirectory(directory.resolve("bin")).resolve("mio")
            val argumentCheck = if (separator) {
                """[ "${'$'}#" -eq 4 ] && [ "${'$'}3" = -- ] && [ "${'$'}4" = mio-ide-argument-probe ]"""
            } else {
                """[ "${'$'}#" -eq 3 ] && [ "${'$'}3" = mio-ide-argument-probe ]"""
            }
            Files.writeString(executable, """
                #!/bin/sh
                [ "${'$'}{MIO_BUNKO+x}" != x ] || exit 2
                case "${'$'}1" in
                  version) echo '$banner' ;;
                  run) [ "${'$'}#" -eq 2 ] || { $argumentCheck; } ;;
                  check)
                    [ "${'$'}2" = --format=json ] || exit 2
                    if grep -q '@' "${'$'}4"; then
                        echo '{"code":"E0001","severity":"error","message":"probe","path":"probe.mio","location":{"offset":0,"line":1,"column":1}}' >&2
                        exit 1
                    fi
                    grep -q 'yobu "kiso/math";' "${'$'}4" || exit 2
                    ${if (embedded) "exit 0" else """[ -d "${'$'}(dirname "${'$'}0")/../bunko/kiso" ]"""}
                    ;;
                  *) exit 2 ;;
                esac
            """.trimIndent())
            assertTrue(executable.toFile().setExecutable(true))
            test(executable)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
