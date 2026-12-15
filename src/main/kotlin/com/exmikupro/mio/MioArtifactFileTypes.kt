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
