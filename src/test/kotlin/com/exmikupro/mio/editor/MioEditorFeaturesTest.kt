package com.exmikupro.mio.editor

import com.exmikupro.mio.semantic.MioProjectModel
import com.exmikupro.mio.semantic.semanticRead
import com.exmikupro.mio.MioFileType
import com.exmikupro.mio.MioLanguage
import com.exmikupro.mio.navigation.MioNamesValidator
import com.intellij.codeInsight.folding.CodeFoldingManager
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class MioEditorFeaturesTest : BasePlatformTestCase() {
    fun testFoldsNestedBlocksAndMultilineComments() {
        myFixture.configureByText(MioFileType.INSTANCE, """
            /* a
             * comment */
            kata Pair {
                left: int64;
            }
            sentaku State {
                Ready;
            }
            waza work() -> unit {
                awase (hai) {
                    baai hai {
                        kaesu;
                    }
                }
            }
        """.trimIndent())
        CodeFoldingManager.getInstance(project).updateFoldRegions(myFixture.editor)
        val regions = myFixture.editor.foldingModel.allFoldRegions
        assertEquals(6, regions.size)
        assertEquals(1, regions.count { it.placeholderText == "/* … */" })
        assertTrue(regions.all { it.isExpanded })
    }

    fun testStructureUsesRegisteredFactoryAndNavigableDeclarations() {
        val file = myFixture.configureByText("structure.mio", """
            yobu "kiso/math";
            waza work(n: int64) -> unit { kaku local = n; }
            kata Pair { left: int64; }
            sentaku State { Ready; }
            teisu constant = 1;
            kaku global = 2;
        """.trimIndent())
        val factory = LanguageStructureViewBuilder.getInstance().forLanguage(MioLanguage)
        assertInstanceOf(factory, MioStructureViewFactory::class.java)
        val builder = factory.getStructureViewBuilder(file) as com.intellij.ide.structureView.TreeBasedStructureViewBuilder
        val model = builder.createStructureViewModel(myFixture.editor)
        try {
            val children = semanticRead { model.root.children }
            assertEquals(listOf("work(n: int64) -> unit", "Pair", "State", "constant", "global"),
                children.map { it.presentation.presentableText })
            assertTrue(children.all { (it as com.intellij.ide.structureView.StructureViewTreeElement).canNavigate() })
        } finally {
            com.intellij.openapi.util.Disposer.dispose(model)
        }
    }

    fun testParameterInfoUsesResolvedSignatureAndSkipsNestedCommas() {
        val file = myFixture.configureByText("params.mio", """
            waza sum(first: int64, second: []int64) -> int64 { kaesu first; }
            waza pair(a: int64, b: int64) -> int64 { kaesu a; }
            sum(pair(1, 2), [3, <caret>4]);
        """.trimIndent())
        val caret = myFixture.caretOffset
        val call = semanticRead { findMioCall(file, caret) }!!
        assertEquals("sum", call.symbol.name)
        assertEquals(listOf("first" to "int64", "second" to "[]int64"),
            call.symbol.parameters.map { it.name to it.type })
        assertEquals(1, call.argument)
        assertNull(semanticRead { findMioCall(file, file.text.indexOf("first:")) })
    }

    fun testLocalRenameUsesResolvedReferencesAndLeavesCommentsAndOtherScopes() {
        val file = myFixture.configureByText("rename.mio", """
            waza one() -> unit {
                kaku item = 1;
                chant(item);
                // item
            }
            waza two() -> unit {
                kaku item = 2;
                chant(item);
            }
        """.trimIndent())
        val declaration = file.findElementAt(file.text.indexOf("item"))!!.parent
        semanticRead { MioProjectModel.getInstance(project).model(file) }
        myFixture.renameElement(declaration, "localValue")
        assertEquals("""
            waza one() -> unit {
                kaku localValue = 1;
                chant(localValue);
                // item
            }
            waza two() -> unit {
                kaku item = 2;
                chant(item);
            }
        """.trimIndent(), file.text)
        assertFalse(MioNamesValidator().isIdentifier("yuzuru", project))
        assertTrue(MioNamesValidator().isIdentifier("localValue", project))
    }

    fun testFallbackKeepsCommentedAndAliasedImports() {
        val text = """
            yobu "z/pkg";
            yobu "kiso/path";
            yobu "kiso/path";
            // keep with the following import
            yobu "z/anchored";
            yobu "a/aliased" as alt;
            yobu "a/inline"; // preserve
            chant(42);
        """.trimIndent()
        val result = organizePlainImports(text, Regex("(?m)^yobu").findAll(text).map { it.range.first }.toSet())
        assertEquals("""
            yobu "kiso/path";

            yobu "z/pkg";
            // keep with the following import
            yobu "z/anchored";
            yobu "a/aliased" as alt;
            yobu "a/inline"; // preserve
            chant(42);
        """.trimIndent(), result)
    }

    fun testCliImportProjectionPreservesUnsavedBody() {
        val source = "yobu \"z/pkg\";\n\nkaku  n   =  1;\n"
        assertEquals("yobu \"kiso/path\";\n\nkaku  n   =  1;\n",
            projectOrganizedImports(source, "yobu \"kiso/path\";\n\nkaku n = 1;\n"))
        assertNull(projectOrganizedImports(source, "yobu \"kiso/path\";\nkaku n = 2;\n"))
    }
}
