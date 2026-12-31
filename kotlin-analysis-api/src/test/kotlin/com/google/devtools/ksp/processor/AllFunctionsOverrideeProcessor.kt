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

package com.google.devtools.ksp.processor

import com.google.devtools.ksp.ApiFeatures
import com.google.devtools.ksp.closestClassDeclaration
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration

/**
 * Logs `findOverridee()` for every function returned by [KSClassDeclaration.getAllFunctions],
 * including inherited ones such as the `equals` / `hashCode` / `toString` members of `kotlin.Any`,
 * for each class named in the processor input.
 */
class AllFunctionsOverrideeProcessor(
    val classNames: List<String>,
    override val apiFeatures: ApiFeatures,
) : AbstractTestProcessor() {
    private val results = mutableListOf<String>()

    override fun toResult(): List<String> = results

    override fun process(resolver: Resolver): List<KSAnnotated> {
        classNames.forEach { className ->
            val subject = resolver.getClassDeclarationByName(className)!!
            results.add("$className:")
            subject
                .getAllFunctions()
                .filterNot { it.simpleName.asString() == "<init>" }
                .map { "${it.toSignature()} -> ${it.findOverridee()?.toSignature()}" }
                .sorted()
                .forEach { results.add(it) }
        }
        return emptyList()
    }

    private fun KSDeclaration.toSignature(): String = buildString {
        append(closestClassDeclaration()?.simpleName?.asString())
        append(".")
        append(simpleName.asString())
        if (this@toSignature is KSFunctionDeclaration) {
            append(
                parameters.joinToString(", ", prefix = "(", postfix = ")") {
                    "${it.name?.asString()}:${it.type.resolve().declaration.simpleName.asString()}"
                }
            )
        }
    }
}
