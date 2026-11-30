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

// TEST PROCESSOR: AllFunctionsOverrideeProcessor
// PROCESSOR INPUT: NoAnyOverrides, ExplicitAnyOverrides, UnrelatedOverloads, ImplementsInterface, PlainClass
// EXPECTED:
// NoAnyOverrides:
// Any.equals(other:Any) -> Any.equals(other:Any)
// Any.hashCode() -> Any.hashCode()
// Any.toString() -> Any.toString()
// NoAnyOverrides.foo() -> null
// ExplicitAnyOverrides:
// ExplicitAnyOverrides.equals(other:Any) -> Any.equals(other:Any)
// ExplicitAnyOverrides.hashCode() -> Any.hashCode()
// ExplicitAnyOverrides.toString() -> Any.toString()
// UnrelatedOverloads:
// Any.equals(other:Any) -> Any.equals(other:Any)
// Any.hashCode() -> Any.hashCode()
// Any.toString() -> Any.toString()
// UnrelatedOverloads.equals(other:String) -> null
// UnrelatedOverloads.hashCode(seed:Int) -> null
// UnrelatedOverloads.toString(radix:Int) -> null
// ImplementsInterface:
// ImplementsInterface.equals(other:Any) -> Any.equals(other:Any)
// ImplementsInterface.foo() -> NoAnyOverrides.foo()
// ImplementsInterface.hashCode() -> Any.hashCode()
// ImplementsInterface.toString() -> Any.toString()
// END

// FILE: Main.kt
interface NoAnyOverrides {
    fun foo(): Int
}

interface ExplicitAnyOverrides {
    override fun equals(other: Any?): Boolean
    override fun hashCode(): Int
    override fun toString(): String
}

interface UnrelatedOverloads {
    fun equals(other: String): Boolean
    fun hashCode(seed: Int): Int
    fun toString(radix: Int): String
}

class ImplementsInterface : NoAnyOverrides {
    override fun foo(): Int = 0
    override fun equals(other: Any?): Boolean = false
    override fun hashCode(): Int = 0
    override fun toString(): String = ""
}

class PlainClass {
    fun bar(): Int = 1
}
