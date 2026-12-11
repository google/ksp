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

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*

/**
 * Generates aggregating outputs for [com.google.devtools.ksp.test.primary.IncrementalAggregatingClasspathIT]:
 * - `p6.log`: declarations of classpath package `p6` (omitted when `p6` is empty).
 * - `services.log`: source classes annotated with `@p1.Service` (omitted when none exist).
 * - `details.log`: nested class, sealed subclasses, enum entries, traversed library types, and top-level
 *   callable/const usages when the corresponding fixtures are present.
 */
class Validator(private val codeGenerator: CodeGenerator) : SymbolProcessor {
    private var processed = false

    @OptIn(KspExperimental::class)
    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (processed) {
            return emptyList()
        }
        processed = true

        val names = resolver.getDeclarationsFromPackage("p6").mapNotNull { it.qualifiedName?.asString() }.toList()
        if (names.isNotEmpty()) {
            codeGenerator.createNewFile(Dependencies(aggregating = true), "", "p6", "log").writer().use { writer ->
                names.sorted().forEach { writer.write("$it\n") }
            }
        }

        val services = resolver.getSymbolsWithAnnotation("p1.Service")
            .filterIsInstance<KSClassDeclaration>()
            .toList()
        if (services.isNotEmpty()) {
            val sources = services.mapNotNull { it.containingFile }.toTypedArray()
            codeGenerator.createNewFile(Dependencies(aggregating = true, *sources), "", "services", "log").writer()
                .use { writer ->
                    services.mapNotNull { it.qualifiedName?.asString() }.sorted().forEach { writer.write("$it\n") }
                }
        }

        val details = mutableListOf<String>()
        resolver.getClassDeclarationByName("p7.Outer")?.let { outer ->
            val inner = outer.declarations.filterIsInstance<KSClassDeclaration>()
                .single { it.simpleName.asString() == "Inner" }
            val props = inner.getDeclaredProperties().map { it.simpleName.asString() }.sorted().joinToString(",")
            details.add("nested:${inner.qualifiedName?.asString()}:$props")
        }
        resolver.getClassDeclarationByName("p7.MySealed")?.let { sealedCls ->
            val subs = sealedCls.getSealedSubclasses()
                .mapNotNull { it.qualifiedName?.asString() }
                .sorted()
                .joinToString(",")
            details.add("sealed:$subs")
        }
        resolver.getClassDeclarationByName("p7.MyEnum")?.let { enumCls ->
            val entries = enumCls.declarations
                .filterIsInstance<KSClassDeclaration>()
                .filter { it.classKind == ClassKind.ENUM_ENTRY }
                .map { it.simpleName.asString() }
                .sorted()
                .joinToString(",")
            details.add("enum:$entries")
        }
        resolver.getClassDeclarationByName("p7.Holder")?.let { holder ->
            val prop = holder.getDeclaredProperties().single { it.simpleName.asString() == "target" }
            val targetCls = prop.type.resolve().declaration as KSClassDeclaration
            val props = targetCls.getDeclaredProperties().map { it.simpleName.asString() }.sorted().joinToString(",")
            details.add("traversed:${targetCls.qualifiedName?.asString()}:$props")
        }
        val useTop = resolver.getAllFiles()
            .flatMap { it.declarations }
            .filterIsInstance<KSClassDeclaration>()
            .singleOrNull { it.qualifiedName?.asString() == "p1.UseTop" }
        if (useTop != null) {
            val tagArg = useTop.annotations.single { it.shortName.asString() == "Tag" }.arguments.single().value
            val propType = useTop.getDeclaredProperties().single { it.simpleName.asString() == "v" }
                .type.resolve().declaration.qualifiedName?.asString()
            details.add("top:tag=$tagArg,type=$propType")
        }
        val useAlias = resolver.getAllFiles()
            .flatMap { it.declarations }
            .filterIsInstance<KSClassDeclaration>()
            .singleOrNull { it.qualifiedName?.asString() == "p1.UseAlias" }
        if (useAlias != null) {
            val prop = useAlias.getDeclaredProperties().single { it.simpleName.asString() == "aliasProp" }
            val resolved = prop.type.resolve()
            val decl = resolved.declaration
            val expanded = (decl as? KSTypeAlias)?.type?.resolve()?.declaration?.qualifiedName?.asString()
                ?: decl.qualifiedName?.asString()
            details.add("alias:${decl.qualifiedName?.asString()}=$expanded")
        }
        if (details.isNotEmpty()) {
            val detailSources = listOfNotNull(useTop?.containingFile, useAlias?.containingFile).toTypedArray()
            codeGenerator.createNewFile(Dependencies(aggregating = true, *detailSources), "", "details", "log")
                .writer().use { writer ->
                    details.forEach { writer.write("$it\n") }
                }
        }

        return emptyList()
    }
}

class TestProcessorProvider : SymbolProcessorProvider {
    override fun create(env: SymbolProcessorEnvironment): SymbolProcessor = Validator(env.codeGenerator)
}
