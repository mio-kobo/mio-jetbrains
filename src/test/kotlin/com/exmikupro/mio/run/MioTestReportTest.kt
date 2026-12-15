package com.exmikupro.mio.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MioTestReportTest {
    @Test
    fun parsesCliSchemaWithDurationsSkipsFailuresAndPackageCompileErrors() {
        val report = MioTestReport.parse("""
            {
              "schema_version":1,
              "packages":[
                {"path":"包","status":"failed","tests":[
                  {"name":"test_ok","path":"ok_test.mio","status":"passed","duration_ms":12},
                  {"name":"test_skip","path":"ok_test.mio","status":"skipped","duration_ms":3,"skip_reason":"缺少环境"},
                  {"name":"test_fail","path":"ok_test.mio","status":"failed","duration_ms":28,
                    "failures":[{"code":"E0602","message":"values differ"}]}
                ]},
                {"path":"broken","status":"compile_failed","tests":[],
                  "error":{"code":"E0605","message":"E0605 broken/main.mio:1:1 invalid source"}}
              ],
              "summary":{"status":"failed","passed":1,"failed":2,"duration_ms":47}
            }
        """.trimIndent())!!
        assertEquals(listOf("passed", "skipped", "failed"), report.packages.first().tests.map { it.status })
        assertEquals(listOf(12L, 3L, 28L), report.packages.first().tests.map { it.durationMs })
        assertEquals("缺少环境", report.packages.first().tests[1].details)
        assertEquals("E0602 values differ", report.packages.first().tests[2].details)
        assertEquals("E0605 broken/main.mio:1:1 invalid source", report.packages.last().error)
    }

    @Test
    fun rejectsTruncatedAndUnknownReports() {
        assertNull(MioTestReport.parse("""{"schema_version":1,"packages":["""))
        assertNull(MioTestReport.parse("""{"schema_version":2,"packages":[],"summary":{"status":"passed"}}"""))
    }

    @Test
    fun escapesServiceMessageSyntaxInCompilerOutput() {
        assertEquals("|[a|'b||c|]|r|n", escapeMioServiceMessage("[a'b|c]\r\n"))
    }
}
