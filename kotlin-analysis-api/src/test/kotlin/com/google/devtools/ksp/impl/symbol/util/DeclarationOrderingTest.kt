/*
 * Copyright 2026 Google LLC
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.devtools.ksp.impl.symbol.util

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.impl.CommandLineKSPLogger
import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.impl.symbol.kotlin.AbstractKSDeclarationImpl
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.Modifier
import com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.analysis.decompiler.stub.file.ClsKotlinBinaryClassCache
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.test.kotlinPathsForDistDirectoryForTests
import org.jetbrains.kotlin.utils.PathUtil
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.Isolated
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.invariantSeparatorsPathString

@OptIn(KspExperimental::class)
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class DeclarationOrderingTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun unmappedDeclarationsPreserveRelativeOrderAndDoNotDependOnCompareOrder() {
        val libJar = compileWithPrivateMethodsStripped(
            """
            package lib

            class Outer {
                fun keptA() {}
                fun keptB() {}

                class Nested {
                    private fun alpha() {}
                    private fun beta() {}
                    fun keptB() {}
                    fun keptA() {}
                }
            }

            class StrippedMethods {
                private fun alpha() {}
                private fun beta() {}
                fun keptB() {}
                fun keptA() {}
            }

            class StrippedOverloads {
                private fun overloaded(x: String) {}
                private fun overloaded(x: Boolean) {}
                fun overloaded(x: Int) {}
                fun overloaded() {}
            }

            enum class StrippedEnum private constructor(val x: Int) {
                FIRST(1),
                SECOND;
                private constructor() : this(0)
            }
            """.trimIndent()
        )

        var ran = false
        val provider = SymbolProcessorProvider {
            object : SymbolProcessor {
                override fun process(resolver: Resolver): List<KSAnnotated> {
                    ran = true

                    val outerNested = checkNotNull(resolver.getClassDeclarationByName("lib.Outer.Nested"))
                    val rawNested = outerNested.declarations
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { !it.isConstructor() }
                        .map { it.simpleName.asString() }
                        .toList()
                    val rawNestedPrivate = rawNested.filter { it == "alpha" || it == "beta" }
                    assertEquals(2, rawNestedPrivate.size)
                    val orderedNested = resolver.getDeclarationsInSourceOrder(outerNested)
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { !it.isConstructor() }
                        .map { it.simpleName.asString() }
                        .toList()
                    assertTrue(rawNested != orderedNested) {
                        "Expected bytecode ordering from Outer\$Nested.class to differ from raw order $rawNested"
                    }
                    assertEquals(listOf("keptB", "keptA") + rawNestedPrivate, orderedNested)

                    val strippedMethods = checkNotNull(resolver.getClassDeclarationByName("lib.StrippedMethods"))
                    val rawPrivate = strippedMethods.declarations
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { Modifier.PRIVATE in it.modifiers }
                        .map { it.simpleName.asString() }
                        .toList()
                    assertEquals(2, rawPrivate.size)
                    val orderedMethods = resolver.getDeclarationsInSourceOrder(strippedMethods)
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { !it.isConstructor() }
                        .map { it.simpleName.asString() }
                        .toList()
                    assertEquals(listOf("keptB", "keptA") + rawPrivate, orderedMethods)

                    val strippedOverloads = checkNotNull(resolver.getClassDeclarationByName("lib.StrippedOverloads"))
                    val rawPrivateOverloads = strippedOverloads.declarations
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { Modifier.PRIVATE in it.modifiers }
                        .mapNotNull { resolver.mapToJvmSignature(it) }
                        .toList()
                    assertEquals(2, rawPrivateOverloads.size)
                    val orderedOverloads = resolver.getDeclarationsInSourceOrder(strippedOverloads)
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { !it.isConstructor() }
                        .mapNotNull { resolver.mapToJvmSignature(it) }
                        .toList()
                    assertEquals(listOf("(I)V", "()V") + rawPrivateOverloads, orderedOverloads)

                    val strippedEnum = checkNotNull(resolver.getClassDeclarationByName("lib.StrippedEnum"))
                    val rawCtors = strippedEnum.declarations
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { it.isConstructor() }
                        .mapNotNull { resolver.mapToJvmSignature(it) }
                        .toList()
                    assertEquals(2, rawCtors.size)
                    val orderedCtors = resolver.getDeclarationsInSourceOrder(strippedEnum)
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { it.isConstructor() }
                        .mapNotNull { resolver.mapToJvmSignature(it) }
                        .toList()
                    assertEquals(rawCtors, orderedCtors)

                    val rawEntries = strippedEnum.declarations
                        .filterIsInstance<KSClassDeclaration>()
                        .filter { it.classKind == ClassKind.ENUM_ENTRY }
                        .map { it.simpleName.asString() }
                        .toList()
                    val orderedEntries = resolver.getDeclarationsInSourceOrder(strippedEnum)
                        .filterIsInstance<KSClassDeclaration>()
                        .filter { it.classKind == ClassKind.ENUM_ENTRY }
                        .map { it.simpleName.asString() }
                        .toList()
                    assertEquals(rawEntries, orderedEntries)

                    // Comparator must treat unmapped items as equal regardless of call order.
                    val unmapped = strippedMethods.declarations
                        .filterIsInstance<KSFunctionDeclaration>()
                        .filter { Modifier.PRIVATE in it.modifiers }
                        .map { it as AbstractKSDeclarationImpl }
                        .toList()
                    val vf = requireNotNull(
                        StandardFileSystems.jar()
                            .findFileByPath("${libJar.invariantSeparatorsPathString}!/lib/StrippedMethods.class")
                    )
                    val binaryClass = requireNotNull(ClsKotlinBinaryClassCache().getKotlinBinaryClass(vf))
                    assertEquals(0, DeclarationOrdering(binaryClass).comparator.compare(unmapped[0], unmapped[1]))
                    assertEquals(0, DeclarationOrdering(binaryClass).comparator.compare(unmapped[1], unmapped[0]))

                    return emptyList()
                }
            }
        }

        val root = Files.createDirectories(tempDir.resolve("main"))
        val srcDir = Files.createDirectories(root.resolve("src")).toFile()
        File(srcDir, "Main.kt").writeText("class Main\n")
        val config = KSPJvmConfig.Builder().apply {
            moduleName = "main"
            sourceRoots = listOf(srcDir)
            libraries = listOf(libJar.toFile())
            projectBaseDir = root.toFile()
            outputBaseDir = root.resolve("out").toFile()
            cachesDir = root.resolve("caches").toFile()
            classOutputDir = root.resolve("out/classes").toFile()
            kotlinOutputDir = root.resolve("out/kotlin").toFile()
            javaOutputDir = root.resolve("out/java").toFile()
            resourceOutputDir = root.resolve("out/res").toFile()
            jvmTarget = "1.8"
            languageVersion = "2.0"
            apiVersion = "2.0"
        }.build()

        assertEquals(
            KotlinSymbolProcessing.ExitCode.OK,
            KotlinSymbolProcessing(config, listOf(provider), CommandLineKSPLogger()).execute()
        )
        assertTrue(ran)
    }

    private fun compileWithPrivateMethodsStripped(source: String): Path {
        val srcDir = Files.createDirectories(tempDir.resolve("libSrc"))
        val classesDir = Files.createDirectories(tempDir.resolve("libClasses"))
        srcDir.resolve("Lib.kt").toFile().writeText(source)

        val out = ByteArrayOutputStream()
        val exitCode = K2JVMCompiler().exec(
            PrintStream(out),
            srcDir.toString(),
            "-d", classesDir.toString(),
            "-no-stdlib",
            "-module-name", "lib",
            "-classpath", PathUtil.kotlinPathsForDistDirectoryForTests.stdlibPath.path
        )
        check(exitCode == ExitCode.OK) { "Compilation failed ($exitCode):\n$out" }

        val jar = tempDir.resolve("lib.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zos ->
            classesDir.toFile().walkTopDown().filter { it.isFile }.forEach { file ->
                val entryName = file.relativeTo(classesDir.toFile()).invariantSeparatorsPath
                val bytes = if (file.extension == "class") {
                    stripPrivateMethods(file.readBytes())
                } else {
                    file.readBytes()
                }
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return jar
    }

    private fun stripPrivateMethods(bytecode: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytecode).accept(
            object : ClassVisitor(Opcodes.API_VERSION, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor? = if (access and Opcodes.ACC_PRIVATE != 0) {
                    null
                } else {
                    super.visitMethod(access, name, descriptor, signature, exceptions)
                }
            },
            0
        )
        return writer.toByteArray()
    }
}
