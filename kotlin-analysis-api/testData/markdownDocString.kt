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

// TEST PROCESSOR: DocStringProcessor
// EXPECTED:
// <init>: Markdown doc for JavaSrc.\n\nSecond paragraph.\n\n    indented code
// <init>: \n Classic doc for JavaSrcClassic.\n\n Second paragraph.\n\n <pre>{@code indented code}</pre>\n
// JavaSrc: Markdown doc for JavaSrc.\n\nSecond paragraph.\n\n    indented code
// JavaSrcClassic: \n Classic doc for JavaSrcClassic.\n\n Second paragraph.\n\n <pre>{@code indented code}</pre>\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field1.field: Single line field doc.
// field1: Single line field doc.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field1Classic.field: \n Single line field doc.\n
// field1Classic: \n Single line field doc.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field2.field: / Leading slash doc.
// field2: / Leading slash doc.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field2Classic.field: \n / Leading slash doc.\n
// field2Classic: \n / Leading slash doc.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field3.field: null
// field3: null
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field3Classic.field: null
// field3Classic: null
// foo: Method doc line 1.\nMethod doc line 2.
// fooClassic: \n Method doc line 1.\n Method doc line 2.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: kotlinVal.field: null
// kotlinVal: null
// END
// FILE: JavaSrc.java
/// Markdown doc for JavaSrc.
///
/// Second paragraph.
///
///     indented code
class JavaSrc {
    /// Method doc line 1.
    /// Method doc line 2.
    int foo() {
        return 0;
    }

    /// Single line field doc.
    int field1 = 0;

    //// Leading slash doc.
    int field2 = 0;

    // Not a doc comment.
    int field3 = 0;
}

// FILE: JavaSrcClassic.java
/**
 * Classic doc for JavaSrcClassic.
 *
 * Second paragraph.
 *
 * <pre>{@code indented code}</pre>
 */
class JavaSrcClassic {
    /**
     * Method doc line 1.
     * Method doc line 2.
     */
    int fooClassic() {
        return 0;
    }

    /**
     * Single line field doc.
     */
    int field1Classic = 0;

    /**
     * / Leading slash doc.
     */
    int field2Classic = 0;

    /* Not a doc comment. */
    int field3Classic = 0;
}

// FILE: KotlinSrc.kt
/// Not a KDoc comment.
val kotlinVal = 0
