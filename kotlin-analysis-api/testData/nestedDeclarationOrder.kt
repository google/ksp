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

// WITH_RUNTIME
// TEST PROCESSOR: NestedDeclarationOrderProcessor
// PROCESSOR INPUT: lib.Outer.SameNames, lib.Outer.TwoMethods, lib.Outer.ThreeMembers, lib.Outer.Inner, lib.Outer.NestedObj, lib.Outer.NestedInterface, lib.Outer.Middle.Deep, lib.Outer.Companion.InCompanion
// EXPECTED:
// lib.Outer.SameNames
// b:Ljava/lang/String;
// a:Ljava/lang/String;
// b:()V
// a:()V
// lib.Outer.TwoMethods
// first:()V
// second:()V
// lib.Outer.ThreeMembers
// b:Ljava/lang/String;
// a:Ljava/lang/String;
// c:Ljava/lang/String;
// b:()V
// a:()V
// c:()V
// lib.Outer.Inner
// b:()V
// a:()V
// lib.Outer.NestedObj
// b:()V
// a:()V
// lib.Outer.NestedInterface
// b:()V
// a:()V
// lib.Outer.Middle.Deep
// b:()V
// a:()V
// lib.Outer.Companion.InCompanion
// b:()V
// a:()V
// END
// MODULE: module1
// FILE: lib/Outer.kt
package lib

class Outer {
    // Opposite order from SameNames to ensure Outer.class is not consulted for nested classes.
    val a: String = ""
    val b: String = ""
    fun a() {}
    fun b() {}

    class SameNames {
        val b: String = ""
        val a: String = ""
        fun b() {}
        fun a() {}
    }

    class TwoMethods {
        fun first() {}
        fun second() {}
    }

    class ThreeMembers {
        val b: String = ""
        val a: String = ""
        val c: String = ""
        fun b() {}
        fun a() {}
        fun c() {}
    }

    inner class Inner {
        fun b() {}
        fun a() {}
    }

    object NestedObj {
        fun b() {}
        fun a() {}
    }

    interface NestedInterface {
        fun b()
        fun a()
    }

    class Middle {
        class Deep {
            fun b() {}
            fun a() {}
        }
    }

    companion object {
        class InCompanion {
            fun b() {}
            fun a() {}
        }
    }
}

// MODULE: main(module1)
// FILE: main.kt
class Main
