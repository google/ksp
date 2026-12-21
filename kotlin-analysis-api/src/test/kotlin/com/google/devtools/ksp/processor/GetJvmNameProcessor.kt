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
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated

@OptIn(KspExperimental::class)
class GetJvmNameProcessor(
    val classNames: List<String>,
    override val apiFeatures: ApiFeatures,
) : AbstractTestProcessor() {
    private val results = mutableListOf<String>()

    override fun toResult(): List<String> = results.toList()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (className in classNames) {
            val clazz = resolver.getClassDeclarationByName(className)!!
            clazz.getDeclaredFunctions()
                .filter { !it.isConstructor() && it.simpleName.asString() !in IGNORED_FUNCTIONS }
                .sortedBy { it.simpleName.asString() }
                .forEach { function ->
                    results.add("$className.${function.simpleName.asString()}: ${resolver.getJvmName(function)}")
                }
            clazz.getDeclaredProperties()
                .sortedBy { it.simpleName.asString() }
                .forEach { property ->
                    property.getter?.let {
                        results.add("$className.get-${property.simpleName.asString()}: ${resolver.getJvmName(it)}")
                    }
                    property.setter?.let {
                        results.add("$className.set-${property.simpleName.asString()}: ${resolver.getJvmName(it)}")
                    }
                }
        }
        return emptyList()
    }

    companion object {
        private val IGNORED_FUNCTIONS = setOf("equals", "hashCode", "toString")
    }
}
