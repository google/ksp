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
// TEST PROCESSOR: InnerClassAsMemberOfProcessor
// EXPECTED:
// outerStringRef.extProp: kotlin.String
// outerStringRef.listPayload: kotlin.collections.List<kotlin.String>
// outerStringRef.payload: kotlin.String
// outerStringRef.bounded: <X: kotlin.String>(Outer.Inner.bounded.X?) -> kotlin.String
// outerStringRef.ext: kotlin.String.() -> kotlin.String
// outerStringRef.identity: (kotlin.String) -> kotlin.String
// outerNullableRef.extProp: kotlin.String?
// outerNullableRef.listPayload: kotlin.collections.List<kotlin.String?>
// outerNullableRef.payload: kotlin.String?
// outerNullableRef.bounded: <X: kotlin.String?>(Outer.Inner.bounded.X?) -> kotlin.String?
// outerNullableRef.ext: kotlin.String?.() -> kotlin.String?
// outerNullableRef.identity: (kotlin.String?) -> kotlin.String?
// boundedStarRef.value: kotlin.Number
// outerInnerGenericRef.innerVal: kotlin.Int
// outerInnerGenericRef.outerVal: kotlin.String
// outerInnerGenericRef.combine: (kotlin.String, kotlin.Int) -> kotlin.Pair<kotlin.String, kotlin.Int>
// deepInnerRef.t1: kotlin.String
// deepInnerRef.t2: kotlin.Int
// deepInnerRef.t3: kotlin.Boolean
// javaInnerRef.field: kotlin.String!
// javaInnerRef.identity: (kotlin.String!) -> kotlin.String!
// javaInnerGenericRef.innerField: kotlin.Int!
// javaInnerGenericRef.outerField: kotlin.String!
// nestedRef.value: kotlin.Int
// midLeafRef.midVal: kotlin.String
// boxInnerRef.Box.elem: kotlin.String
// boxInnerRef.Box.getElem: () -> kotlin.String
// subInnerRef.BaseInner.baseVal: kotlin.String
// subInnerRef.BaseInner.baseFn: () -> kotlin.String
// concreteSubInnerRef.BaseInner.baseVal: kotlin.Int
// concreteSubInnerRef.BaseInner.baseFn: () -> kotlin.Int
// derivedInnerRef.BaseInner.basePayload: kotlin.String
// derivedInnerRef.BaseInner.baseIdentity: (kotlin.String) -> kotlin.String
// END

// MODULE: lib
// FILE: placeholder.kt
// FILE: JavaOuter.java
public class JavaOuter<T> {
    public class JavaInner {
        public T field;
        public T identity(T arg) {
            return arg;
        }
    }

    public class JavaInnerGeneric<U> {
        public T outerField;
        public U innerField;
    }
}

// MODULE: main(lib)
// FILE: Input.kt
interface Box<E> {
    val elem: E
    fun getElem(): E
}

class Outer<T> {
    inner class Inner {
        val payload: T = TODO()
        val listPayload: List<T> = TODO()
        val T.extProp: T get() = TODO()
        fun identity(x: T): T = TODO()
        fun T.ext(): T = TODO()
        fun <X : T> bounded(x: X?): T = TODO()
    }

    inner class InnerGeneric<U> {
        val outerVal: T = TODO()
        val innerVal: U = TODO()
        fun combine(t: T, u: U): Pair<T, U> = TODO()
    }

    inner class BoxInner : Box<T> {
        override val elem: T = TODO()
        override fun getElem(): T = TODO()
    }

    open inner class BaseInner {
        val basePayload: T = TODO()
        fun baseIdentity(x: T): T = TODO()
    }

    inner class DerivedInner : BaseInner()
}

class BoundedOuter<T : Number> {
    inner class Inner {
        val value: T = TODO()
    }
}

class Level1<T1> {
    inner class Level2<T2> {
        inner class Level3<T3> {
            val t1: T1 = TODO()
            val t2: T2 = TODO()
            val t3: T3 = TODO()
        }
    }
}

open class BaseOuter<X> {
    open inner class BaseInner {
        val baseVal: X = TODO()
        fun baseFn(): X = TODO()
    }

    open inner class MidInner : BaseInner()
}

class SubOuter<Y> : BaseOuter<Y>() {
    inner class SubInner : MidInner()
}

class ConcreteSubOuter : BaseOuter<Int>() {
    inner class ConcreteSubInner : BaseInner()
}

class GenericOuter<T> {
    class Nested {
        val value: Int = 0
    }

    class Mid<U> {
        inner class Leaf {
            val midVal: U = TODO()
        }
    }
}

val outerStringRef: Outer<String>.Inner = TODO()
val outerNullableRef: Outer<String?>.Inner = TODO()
val boundedStarRef: BoundedOuter<*>.Inner = TODO()
val outerInnerGenericRef: Outer<String>.InnerGeneric<Int> = TODO()
val deepInnerRef: Level1<String>.Level2<Int>.Level3<Boolean> = TODO()
val boxInnerRef: Outer<String>.BoxInner = TODO()
val subInnerRef: SubOuter<String>.SubInner = TODO()
val concreteSubInnerRef: ConcreteSubOuter.ConcreteSubInner = TODO()
val javaInnerRef: JavaOuter<String>.JavaInner = TODO()
val javaInnerGenericRef: JavaOuter<String>.JavaInnerGeneric<Int> = TODO()
val nestedRef: GenericOuter.Nested = TODO()
val midLeafRef: GenericOuter.Mid<String>.Leaf = TODO()
val derivedInnerRef: Outer<String>.DerivedInner = TODO()
