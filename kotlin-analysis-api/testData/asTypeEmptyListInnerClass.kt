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
// TEST PROCESSOR: AsTypeEmptyListInnerClassProcessor
// EXPECTED:
// C1.asType(emptyList()): C1<INVARIANT T1>
// C1 round-trip isError: false
// C1 starProjection argument count: 1
// C1.C2.asType(emptyList()): C1.C2<INVARIANT T2, INVARIANT T1>
// C1.C2 round-trip isError: false
// C1.C2 starProjection argument count: 2
// C1.C2.C3.asType(emptyList()): C1.C2.C3<INVARIANT T3, INVARIANT T2, INVARIANT T1>
// C1.C2.C3 round-trip isError: false
// C1.C2.C3 starProjection argument count: 3
// C1.C4.asType(emptyList()): C1.C4<INVARIANT T4>
// C1.C4 round-trip isError: false
// C1.C4 starProjection argument count: 1
// C1.C4.C5.asType(emptyList()): C1.C4.C5<INVARIANT T5, INVARIANT T4>
// C1.C4.C5 round-trip isError: false
// C1.C4.C5 starProjection argument count: 2
// J1.asType(emptyList()): J1<INVARIANT T1>
// J1 round-trip isError: false
// J1 starProjection argument count: 1
// J1.J2.asType(emptyList()): J1.J2<INVARIANT T2, INVARIANT T1>
// J1.J2 round-trip isError: false
// J1.J2 starProjection argument count: 2
// J1.J2.J3.asType(emptyList()): J1.J2.J3<INVARIANT T3, INVARIANT T2, INVARIANT T1>
// J1.J2.J3 round-trip isError: false
// J1.J2.J3 starProjection argument count: 3
// J1.J4.asType(emptyList()): J1.J4<INVARIANT T4>
// J1.J4 round-trip isError: false
// J1.J4 starProjection argument count: 1
// J1.J4.J5.asType(emptyList()): J1.J4.J5<INVARIANT T5, INVARIANT T4>
// J1.J4.J5 round-trip isError: false
// J1.J4.J5 starProjection argument count: 2
// END
// FILE: C1.kt
class C1<T1> {
    inner class C2<T2> {
        inner class C3<T3>
    }

    class C4<T4> {
        inner class C5<T5>
    }
}

// FILE: J1.java
class J1<T1> {
    class J2<T2> {
        class J3<T3> {}
    }

    static class J4<T4> {
        class J5<T5> {}
    }
}