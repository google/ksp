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
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration

class AsTypeEmptyListInnerClassProcessor(override val apiFeatures: ApiFeatures) : AbstractTestProcessor() {
    private val results = mutableListOf<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        testAsTypeEmptyList(resolver.getClassDeclarationByName("C1")!!, "C1")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("C1.C2")!!, "C1.C2")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("C1.C2.C3")!!, "C1.C2.C3")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("C1.C4")!!, "C1.C4")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("C1.C4.C5")!!, "C1.C4.C5")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("J1")!!, "J1")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("J1.J2")!!, "J1.J2")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("J1.J2.J3")!!, "J1.J2.J3")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("J1.J4")!!, "J1.J4")
        testAsTypeEmptyList(resolver.getClassDeclarationByName("J1.J4.J5")!!, "J1.J4.J5")
        return emptyList()
    }

    private fun testAsTypeEmptyList(decl: KSClassDeclaration, name: String) {
        // For inner classes, asType(emptyList()) should include the enclosing inner classes'
        // type parameters (innermost-first), matching asStarProjectedType() and resolved
        // KSType.arguments. A non-inner nested class only contributes its own parameters.
        val type = decl.asType(emptyList())
        val args = type.arguments.joinToString(", ") { it.toString() }
        results.add("$name.asType(emptyList()): ${type.declaration.qualifiedName!!.asString()}<$args>")
        // The returned type must round-trip back into asType(...) and agree with starProjection().
        results.add("$name round-trip isError: ${decl.asType(type.arguments).isError}")
        results.add("$name starProjection argument count: ${type.starProjection().arguments.size}")
    }

    override fun toResult(): List<String> {
        return results
    }
}