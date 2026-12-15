package com.exmikupro.mio.semantic

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import java.util.concurrent.Callable

internal fun <T> semanticRead(action: () -> T): T =
    ApplicationManager.getApplication().executeOnPooledThread(Callable {
        ReadAction.compute<T, RuntimeException> { action() }
    }).get()
