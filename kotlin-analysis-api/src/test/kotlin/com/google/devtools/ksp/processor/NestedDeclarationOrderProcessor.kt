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
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration

@KspExperimental
class NestedDeclarationOrderProcessor(
    private val classNames: List<String>,
    override val apiFeatures: ApiFeatures,
) : AbstractTestProcessor() {
    private val result = mutableListOf<String>()

    override fun toResult() = result

    override fun process(resolver: Resolver): List<KSAnnotated> {
        for (className in classNames) {
            val klass = checkNotNull(resolver.getClassDeclarationByName(className)) {
                "cannot find $className"
            }
            val ordered = resolver.getDeclarationsInSourceOrder(klass).toList()
            result.add(klass.qualifiedName!!.asString())
            ordered.filterIsInstance<KSPropertyDeclaration>().mapTo(result) {
                it.toSignature(resolver)
            }
            ordered
                .filterIsInstance<KSFunctionDeclaration>()
                .filter { !it.isConstructor() }
                .mapTo(result) { it.toSignature(resolver) }
        }
        return emptyList()
    }

    private fun KSDeclaration.toSignature(resolver: Resolver) =
        "${simpleName.asString()}:${resolver.mapToJvmSignature(this)}"
}
