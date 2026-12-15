package com.exmikupro.mio.semantic

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class MioProjectModelCacheTest : BasePlatformTestCase() {
    fun testAliasDiscoveryOnlyLoadsMatchingPackagesAndReusesUnchangedFiles() {
        val library = myFixture.addFileToProject(
            "bunko/kiso/target/api.mio",
            "koukai waza old() -> unit {}\nwaza hidden() -> unit {}",
        )
        repeat(25) { i -> myFixture.addFileToProject("bunko/unrelated$i/pkg$i/api.mio", "koukai teisu other = 1;") }
        val context = myFixture.configureByText("main.mio", "target.old();")
        val model = MioProjectModel.getInstance(project)
        val first = semanticRead { model.packagesByAlias(context, "target").single().symbols.single() }
        assertEquals("old", first.name)
        assertSame(first, semanticRead { model.availablePackage(context, "kiso/target")!!.symbols.single() })

        val documents = PsiDocumentManager.getInstance(project)
        val document = documents.getDocument(library)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText("koukai waza edited() -> unit {}")
            documents.commitDocument(document)
        }
        val edited = semanticRead { model.availablePackage(context, "kiso/target")!!.symbols.single() }
        assertNotSame(first, edited)
        assertEquals("edited", edited.name)
        assertEquals("edited", semanticRead { model.importedSymbolLocations(context, "kiso/target").single().symbol.name })
    }

    fun testExportSummaryCacheEvictsLeastRecentlyUsedFile() {
        val context = myFixture.configureByText("main.mio", "")
        repeat(MioProjectModel.SUMMARY_CAPACITY + 1) { i ->
            myFixture.addFileToProject("bunko/pkg$i/api.mio", "koukai teisu value = $i;")
        }
        val model = MioProjectModel.getInstance(project)
        semanticRead {
            fun symbol(index: Int) = model.availablePackage(context, "pkg$index")!!.symbols.single()
            val first = symbol(0)
            val oldest = symbol(1)
            for (index in 2 until MioProjectModel.SUMMARY_CAPACITY) symbol(index)
            assertSame(first, symbol(0))
            symbol(MioProjectModel.SUMMARY_CAPACITY)
            assertSame(first, symbol(0))
            assertNotSame(oldest, symbol(1))
        }
    }

    fun testColdEdtQueryDoesNotParseSource() {
        val context = com.intellij.psi.PsiFileFactory.getInstance(project).createFileFromText(
            "main.mio", com.exmikupro.mio.MioFileType.INSTANCE, "koukai teisu value = 1;",
        )
        val model = MioProjectModel.getInstance(project)
        assertFalse(model.model(context).isReady)
        val parsed = semanticRead { model.model(context) }
        assertTrue(parsed.isReady)
        assertSame(parsed, model.model(context))
    }
}
