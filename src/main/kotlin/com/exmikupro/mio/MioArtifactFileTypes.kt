package com.exmikupro.mio

import com.intellij.openapi.fileTypes.FileType

class MioTraceFileType private constructor() : FileType {
    override fun getName() = "Mio Trace"
    override fun getDescription() = "Mio Flight Recorder trace"
    override fun getDefaultExtension() = "mttd"
    override fun getIcon() = MioIcons.FILE
    override fun isBinary() = true

    companion object {
        @JvmField val INSTANCE = MioTraceFileType()
    }
}

class MioMochiFileType private constructor() : FileType {
    override fun getName() = "Mochi"
    override fun getDescription() = "Mio Mochi bytecode"
    override fun getDefaultExtension() = "mochi"
    override fun getIcon() = MioIcons.FILE
    override fun isBinary() = true

    companion object {
        @JvmField val INSTANCE = MioMochiFileType()
    }
}

class MioShioLogFileType private constructor() : FileType {
    override fun getName() = "Shio Log"
    override fun getDescription() = "Shio incremental build ledger"
    override fun getDefaultExtension() = "shio_log"
    override fun getIcon() = MioIcons.SHIO
    override fun isBinary() = false

    companion object {
        @JvmField val INSTANCE = MioShioLogFileType()
    }
}

class MioInterfaceFileType private constructor() : FileType {
    override fun getName() = "Mio Interface"
    override fun getDescription() = "Mio compiled module interface digest"
    override fun getDefaultExtension() = "mioi"
    override fun getIcon() = MioIcons.MIOI
    override fun isBinary() = true

    companion object {
        @JvmField val INSTANCE = MioInterfaceFileType()
    }
}
