package com.exmikupro.mio.run

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key

internal class MioTestProcessHandler(command: GeneralCommandLine) : OSProcessHandler(command) {
    private val json = StringBuilder()
    private val errors = StringBuilder()

    override fun notifyTextAvailable(text: String, outputType: Key<*>) {
        when (outputType) {
            ProcessOutputTypes.STDOUT -> json.append(text)
            ProcessOutputTypes.STDERR -> errors.append(text)
            else -> super.notifyTextAvailable(text, outputType)
        }
    }

    override fun onOSProcessTerminated(exitCode: Int) {
        try {
            if (getUserData(TERMINATION_REQUESTED) != true) publishReport(exitCode)
        } finally {
            super.onOSProcessTerminated(exitCode)
        }
    }

    private fun publishReport(exitCode: Int) {
        if (errors.isNotBlank()) message("message", "text" to errors.toString().trim(), "status" to "ERROR")
        val report = MioTestReport.parse(json.toString())
        if (report == null) {
            message(
                "message", "text" to "无法读取 Mio 测试报告（退出码 $exitCode）。请确认 SDK 支持 mio test --format=json。\n$json",
                "status" to "ERROR",
            )
            return
        }
        for (pkg in report.packages) {
            if (pkg.tests.isEmpty() && pkg.status != "compile_failed") continue
            message("testSuiteStarted", "name" to pkg.path)
            if (pkg.status == "compile_failed") {
                val title = "Mio 编译失败"
                message("message", "text" to "$title\n${pkg.path}\n${pkg.error}", "status" to "ERROR")
                if (pkg.tests.isEmpty()) {
                    message("testStarted", "name" to title)
                    message("testFailed", "name" to title, "message" to pkg.error.ifBlank { title })
                    message("testFinished", "name" to title, "duration" to "0")
                }
            }
            for (test in pkg.tests) {
                message("testStarted", "name" to test.name)
                when (test.status) {
                    "skipped" -> message("testIgnored", "name" to test.name, "message" to test.details)
                    "failed", "compile_failed" -> message(
                        "testFailed", "name" to test.name, "message" to test.details.ifBlank { test.status },
                        "details" to test.path,
                    )
                }
                message("testFinished", "name" to test.name, "duration" to test.durationMs.toString())
            }
            message("testSuiteFinished", "name" to pkg.path)
        }
        if (report.status == "no_tests") message("message", "text" to "没有找到匹配的 Mio 测试。")
    }

    private fun message(type: String, vararg attributes: Pair<String, String>) {
        val fields = attributes.joinToString("") { (key, value) -> " $key='${escapeMioServiceMessage(value)}'" }
        super.notifyTextAvailable("##teamcity[$type$fields]\n", ProcessOutputTypes.STDOUT)
    }
}

internal fun escapeMioServiceMessage(value: String): String =
    value.replace("|", "||").replace("'", "|'").replace("\r", "|r").replace("\n", "|n")
        .replace("[", "|[").replace("]", "|]")
