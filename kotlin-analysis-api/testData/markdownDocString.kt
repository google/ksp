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
// <init>: Explicit constructor doc.
// <init>: Markdown doc for JavaSrc.\n\nSecond paragraph.\n\n    indented code
// <init>: \n Classic doc for JavaSrcClassic.\n\n Second paragraph.\n\n <pre>{@code indented code}</pre>\n
// <init>: \n Explicit classic constructor doc.\n
// <init>: null
// <init>: null
// ENTRY_CLASSIC: \n Classic enum entry doc.\n
// ENTRY_MD: Enum entry doc.
// JavaClassicEnum: \n Classic enum doc.\n
// JavaClassicNested: \n Nested classic class doc.\n
// JavaMarkdownEnum: Enum doc.
// JavaMarkdownNested: Nested class doc.
// JavaSrc: Markdown doc for JavaSrc.\n\nSecond paragraph.\n\n    indented code
// JavaSrcClassic: \n Classic doc for JavaSrcClassic.\n\n Second paragraph.\n\n <pre>{@code indented code}</pre>\n
// JavaUndocumented: null
// JavaUndocumentedClassic: null
// EXPECT ENABLE_BACKING_FIELDS = TRUE: allBlankClassic.field: \n\n\n
// allBlankClassic: \n\n\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: allBlankMd.field: \n
// allBlankMd: \n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: blankInCode.field: Code:\n\n    line1\n    \n    line2
// blankInCode: Code:\n\n    line1\n    \n    line2
// EXPECT ENABLE_BACKING_FIELDS = TRUE: blankInCodeClassic.field: \n Code:\n\n <pre>{@code\n     line1\n     \n     line2\n }</pre>\n
// blankInCodeClassic: \n Code:\n\n <pre>{@code\n     line1\n     \n     line2\n }</pre>\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: blockBeforeClassic.field: \n Classic after block.\n
// blockBeforeClassic: \n Classic after block.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: blockBeforeMd.field: Markdown after block.
// blockBeforeMd: Markdown after block.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: boundedDoc.field: \nBounded.\n
// boundedDoc: \nBounded.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: boundedDocClassic.field: \n\n Bounded.\n\n
// boundedDocClassic: \n\n Bounded.\n\n
// entries: Enum doc.
// entries: \n Classic enum doc.\n
// fencedCode: Example:\n\n```java\n// line comment in code\n/// triple slash in code\nint x = 0;\n```
// fencedCodeClassic: \n Example:\n\n <pre>{@code\n // line comment in code\n /// triple slash in code\n int x = 0;\n }</pre>\n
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
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field4.field: No space.\n With space.
// field4: No space.\n With space.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field4Classic.field: \nNo space.\n With space.\n
// field4Classic: \nNo space.\n With space.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field5.field: Extra indent line 1.\nExtra indent line 2.
// field5: Extra indent line 1.\nExtra indent line 2.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field5Classic.field: \n   Extra indent line 1.\n   Extra indent line 2.\n
// field5Classic: \n   Extra indent line 1.\n   Extra indent line 2.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field6.field: Hard break.  \nNext line.
// field6: Hard break.  \nNext line.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field6Classic.field: \n Hard break.  \n Next line.\n
// field6Classic: \n Hard break.  \n Next line.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field7.field: Preceded by line comment.
// field7: Preceded by line comment.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field7Classic.field: \n Preceded by line comment.\n
// field7Classic: \n Preceded by line comment.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field8.field: Owned doc.
// field8: Owned doc.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: field8Classic.field: \n Owned doc.\n
// field8Classic: \n Owned doc.\n
// foo: Method doc line 1.\nMethod doc line 2.
// fooClassic: \n Method doc line 1.\n Method doc line 2.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: kotlinKDocAfterSlashes.field: \n KDoc after line comment.\n
// kotlinKDocAfterSlashes: \n KDoc after line comment.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: kotlinVal.field: null
// kotlinVal: null
// EXPECT ENABLE_BACKING_FIELDS = TRUE: mixedClassicLast.field: \n Classic after markdown.\n
// mixedClassicLast: \n Classic after markdown.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: mixedMdLast.field: Markdown after classic.
// mixedMdLast: Markdown after classic.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: splitClassic.field: \n Second classic.\n
// splitClassic: \n Second classic.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: splitMd.field: Second markdown.
// splitMd: Second markdown.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: tabIndented.field: Tab before and after.\nTab indent inside.
// tabIndented: Tab before and after.\nTab indent inside.
// EXPECT ENABLE_BACKING_FIELDS = TRUE: tabIndentedClassic.field: \n Tab before and after.\n	Tab indent inside.\n
// tabIndentedClassic: \n Tab before and after.\n	Tab indent inside.\n
// EXPECT ENABLE_BACKING_FIELDS = TRUE: undocumentedClassicMember.field: null
// undocumentedClassicMember: null
// EXPECT ENABLE_BACKING_FIELDS = TRUE: undocumentedMember.field: null
// undocumentedMember: null
// valueOf: Enum doc.
// valueOf: \n Classic enum doc.\n
// values: Enum doc.
// values: \n Classic enum doc.\n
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

    ///No space.
    /// With space.
    int field4 = 0;

    ///   Extra indent line 1.
    ///   Extra indent line 2.
    int field5 = 0;

    /// Hard break.
    /// Next line.
    int field6 = 0;

    // Preceding line comment.
    /// Preceded by line comment.
    int field7 = 0;

    /// Unassociated doc.

    /// Owned doc.
    int field8 = 0;

    ///
    /// Bounded.
    ///
    int boundedDoc = 0;

    ///
    ///
    int allBlankMd = 0;

    /// Code:
    ///
    ///     line1
    ///
    ///     line2
    int blankInCode = 0;

	/// Tab before and after.
	///	Tab indent inside.
	int tabIndented = 0;

    /**
     * Classic before markdown.
     */
    /// Markdown after classic.
    int mixedMdLast = 0;

    /// Markdown before classic.
    /**
     * Classic after markdown.
     */
    int mixedClassicLast = 0;

    /* Block comment. */
    /// Markdown after block.
    int blockBeforeMd = 0;

    /// First markdown.
    // Line comment separator.
    /// Second markdown.
    int splitMd = 0;

    /// Example:
    ///
    /// ```java
    /// // line comment in code
    /// /// triple slash in code
    /// int x = 0;
    /// ```
    void fencedCode() {}

    /// Nested class doc.
    static class JavaMarkdownNested {
        /// Explicit constructor doc.
        JavaMarkdownNested() {}
    }
}

/// Enum doc.
enum JavaMarkdownEnum {
    /// Enum entry doc.
    ENTRY_MD
}

// Regular header comment on undocumented class.
class JavaUndocumented {
    // Regular header on undocumented member.
    int undocumentedMember = 0;

    /// Orphan markdown doc inside class body.

    /** Orphan classic doc inside class body. */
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

    /**
     *No space.
     * With space.
     */
    int field4Classic = 0;

    /**
     *   Extra indent line 1.
     *   Extra indent line 2.
     */
    int field5Classic = 0;

    /**
     * Hard break.
     * Next line.
     */
    int field6Classic = 0;

    // Preceding line comment.
    /**
     * Preceded by line comment.
     */
    int field7Classic = 0;

    /**
     * Unassociated doc.
     */

    /**
     * Owned doc.
     */
    int field8Classic = 0;

    /**
     *
     * Bounded.
     *
     */
    int boundedDocClassic = 0;

    /**
     *
     *
     */
    int allBlankClassic = 0;

    /**
     * Code:
     *
     * <pre>{@code
     *     line1
     *
     *     line2
     * }</pre>
     */
    int blankInCodeClassic = 0;

	/**
	 * Tab before and after.
	 *	Tab indent inside.
	 */
	int tabIndentedClassic = 0;

    /* Block comment. */
    /**
     * Classic after block.
     */
    int blockBeforeClassic = 0;

    /**
     * First classic.
     */
    // Line comment separator.
    /**
     * Second classic.
     */
    int splitClassic = 0;

    /**
     * Example:
     *
     * <pre>{@code
     * // line comment in code
     * /// triple slash in code
     * int x = 0;
     * }</pre>
     */
    void fencedCodeClassic() {}

    /**
     * Nested classic class doc.
     */
    static class JavaClassicNested {
        /**
         * Explicit classic constructor doc.
         */
        JavaClassicNested() {}
    }
}

/**
 * Classic enum doc.
 */
enum JavaClassicEnum {
    /**
     * Classic enum entry doc.
     */
    ENTRY_CLASSIC
}

/* Regular header comment on undocumented classic class. */
class JavaUndocumentedClassic {
    /* Regular header on undocumented classic member. */
    int undocumentedClassicMember = 0;

    /** Orphan classic doc inside classic class body. */
}

// FILE: KotlinSrc.kt
/// Not a KDoc comment.
val kotlinVal = 0

/// Line comment before KDoc.
/**
 * KDoc after line comment.
 */
val kotlinKDocAfterSlashes = 0
