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

import com.google.common.collect.ImmutableListMultimap
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.KSAnnotated

class TestProcessor(private val logger: KSPLogger, private val probeKsp: Boolean) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        // Probe a KSP implementation class: visible when processors inherit KSP's classloader (default),
        // and hidden (ClassNotFoundException) when ksp.classloader.isolateProcessors=true.
        val visible = probeKsp && try {
            Class.forName("com.google.devtools.ksp.impl.KSPLoader")
            true
        } catch (e: ClassNotFoundException) {
            false
        }
        logger.warn("KSPLoader visible: $visible")
        // KSP also bundles this unrelocated, but the processor has its own copy (via kotlin-stdlib), so no warning.
        Class.forName("org.jetbrains.annotations.NotNull")
        // Missing from KSP's Guava 33.2.0, so this throws NoSuchMethodError unless the processor's Guava is used.
        ImmutableListMultimap.builderWithExpectedKeys<String, String>(1)
        logger.warn("Resolved: ${resolver.getClassDeclarationByName("Foo")?.qualifiedName?.asString()}")
        return emptyList()
    }
}

class TestProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment) =
        TestProcessor(environment.logger, environment.options["probeKsp"] != "false")
}
