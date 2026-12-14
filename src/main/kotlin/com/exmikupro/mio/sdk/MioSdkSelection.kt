package com.exmikupro.mio.sdk

import com.exmikupro.mio.diagnostics.MioSettings
import com.intellij.openapi.project.Project
import java.nio.file.Path

object MioSdkSelection {
    fun selected(project: Project): MioSdk? {
        val id = MioSettings.getInstance(project).selectedSdkId
        return id.takeIf(String::isNotBlank)?.let(MioSdkRegistry.getInstance()::find)
    }

    fun configureEnvironment(project: Project, environment: MutableMap<String, String>) {
        configureEnvironment(environment, bunkoPath(project)?.toString())
    }

    internal fun configureEnvironment(environment: MutableMap<String, String>, bunko: String?) {
        environment.keys.removeIf { it.equals("MIO_BUNKO", ignoreCase = true) }
        if (bunko != null) environment["MIO_BUNKO"] = bunko
    }

    fun bunkoPath(project: Project): Path? {
        val settings = MioSettings.getInstance(project)
        val configured = settings.bunkoPath.ifBlank { selected(project)?.bunkoPath.orEmpty() }
        return MioBunkoValidator.configuredRoot(configured)
    }
}
