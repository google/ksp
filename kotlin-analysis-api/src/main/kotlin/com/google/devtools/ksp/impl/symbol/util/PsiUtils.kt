/*
 * Copyright 2023 Google LLC
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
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

package com.google.devtools.ksp.impl.symbol.util

import com.google.devtools.ksp.InternalKSPException
import com.google.devtools.ksp.impl.symbol.kotlin.toLocation
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.Modifier
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocCommentBase
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.javadoc.PsiDocComment
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtModifierList
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.psiUtil.siblings

private val LINE_SEPARATORS = listOf("\r\n", "\n", "\r")

private fun String.detectLineSeparator(): String = findAnyOf(LINE_SEPARATORS)?.second ?: ""

/** Parses a traditional `/** ... */` KDoc or Javadoc comment into its doc string content. */
private fun parseClassicDocString(raw: String): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("/**") || !trimmed.endsWith("*/"))
        return null
    val lineSep = trimmed.detectLineSeparator()
    return trimmed.trim('/').trim('*').lines().joinToString(lineSep) {
        it.trimStart().trimStart('*')
    }
}

/**
 * Parses a Java JEP 467 Markdown documentation comment (`/// ...`) by stripping each line's
 * leading whitespace and `///` prefix, then removing common incidental indentation while preserving
 * trailing whitespace.
 */
private fun parseMarkdownDocString(raw: String): String? {
    val trimmed = raw.trim('\r', '\n')
    if (!isMarkdownString(trimmed)) {
        return null
    }
    val lineSep = trimmed.detectLineSeparator()
    val strippedLines = trimmed.lines().map { line ->
        // JEP 467: strip optional leading whitespace and only the initial three slashes.
        line.trimStart { Character.isWhitespace(it) }.removePrefix("///")
    }
    val effectiveIndentation = computeSmallestCommonIndentation(strippedLines)
    return strippedLines.joinToString(lineSep) { it.drop(effectiveIndentation) }
}

/**
 * Helper function for [parseMarkdownDocString].
 *
 * Returns true if the string begins with `///` denoting a Markdown comment.
 * The input must be trimmed for whitespace.
 */
private fun isMarkdownString(trimmedStr: String): Boolean {
    val firstNonWs = trimmedStr.indexOfFirst { !Character.isWhitespace(it) }
    return firstNonWs != -1 || trimmedStr.startsWith("///", startIndex = firstNonWs)
}

/**
 * Helper function for [parseMarkdownDocString].
 */
private fun computeSmallestCommonIndentation(strippedLines: List<String>): Int {
    var minIndent = Int.MAX_VALUE
    for (line in strippedLines) {
        val indent = line.indexOfFirst { !Character.isWhitespace(it) }
        if (indent != -1 && indent < minIndent) {
            minIndent = indent
        }
    }
    return if (minIndent == Int.MAX_VALUE) 0 else minIndent
}

/** Returns the parsed doc string attached to this PSI element, or `null` if none exists. */
fun PsiElement.getDocString(): String? =
    // Stop before the first non-whitespace/non-comment child so we never descend past declaration
    // headers into class or enum bodies, and pick the nearest PsiDocCommentBase before the declaration.
    this.firstChild
        ?.siblings()
        ?.takeWhile { it is PsiWhiteSpace || it is PsiComment }
        ?.lastOrNull { it is PsiDocCommentBase }
        ?.let { comment ->
            when {
                comment is PsiDocComment && comment.isMarkdownComment -> parseMarkdownDocString(comment.text)
                else -> parseClassicDocString(comment.text)
            }
        }

fun KtModifierListOwner.toKSModifiers(): Set<Modifier> = modifierList.toKSModifiers()

fun KtModifierList?.toKSModifiers(): Set<Modifier> {
    if (this == null)
        return emptySet()
    val modifiers = mutableSetOf<Modifier>()
    modifiers.addAll(
        modifierMap.entries
            .filter { hasModifier(it.key) }
            .map { it.value }
    )
    return modifiers
}

val modifierMap = mapOf(
    KtTokens.PUBLIC_KEYWORD to Modifier.PUBLIC,
    KtTokens.PRIVATE_KEYWORD to Modifier.PRIVATE,
    KtTokens.INTERNAL_KEYWORD to Modifier.INTERNAL,
    KtTokens.PROTECTED_KEYWORD to Modifier.PROTECTED,
    KtTokens.IN_KEYWORD to Modifier.IN,
    KtTokens.OUT_KEYWORD to Modifier.OUT,
    KtTokens.OVERRIDE_KEYWORD to Modifier.OVERRIDE,
    KtTokens.LATEINIT_KEYWORD to Modifier.LATEINIT,
    KtTokens.ENUM_KEYWORD to Modifier.ENUM,
    KtTokens.SEALED_KEYWORD to Modifier.SEALED,
    KtTokens.ANNOTATION_KEYWORD to Modifier.ANNOTATION,
    KtTokens.DATA_KEYWORD to Modifier.DATA,
    KtTokens.INNER_KEYWORD to Modifier.INNER,
    KtTokens.FUN_KEYWORD to Modifier.FUN,
    KtTokens.VALUE_KEYWORD to Modifier.VALUE,
    KtTokens.SUSPEND_KEYWORD to Modifier.SUSPEND,
    KtTokens.TAILREC_KEYWORD to Modifier.TAILREC,
    KtTokens.OPERATOR_KEYWORD to Modifier.OPERATOR,
    KtTokens.INFIX_KEYWORD to Modifier.INFIX,
    KtTokens.INLINE_KEYWORD to Modifier.INLINE,
    KtTokens.EXTERNAL_KEYWORD to Modifier.EXTERNAL,
    KtTokens.ABSTRACT_KEYWORD to Modifier.ABSTRACT,
    KtTokens.FINAL_KEYWORD to Modifier.FINAL,
    KtTokens.OPEN_KEYWORD to Modifier.OPEN,
    KtTokens.VARARG_KEYWORD to Modifier.VARARG,
    KtTokens.NOINLINE_KEYWORD to Modifier.NOINLINE,
    KtTokens.CROSSINLINE_KEYWORD to Modifier.CROSSINLINE,
    KtTokens.REIFIED_KEYWORD to Modifier.REIFIED,
    KtTokens.EXPECT_KEYWORD to Modifier.EXPECT,
    KtTokens.ACTUAL_KEYWORD to Modifier.ACTUAL,
    KtTokens.CONST_KEYWORD to Modifier.CONST
)

fun KtClassOrObject.getClassType(): ClassKind {
    return when (this) {
        is KtObjectDeclaration -> ClassKind.OBJECT
        is KtEnumEntry -> ClassKind.ENUM_ENTRY
        is KtClass -> when {
            this.isEnum() -> ClassKind.ENUM_CLASS
            this.isInterface() -> ClassKind.INTERFACE
            this.isAnnotation() -> ClassKind.ANNOTATION_CLASS
            else -> ClassKind.CLASS
        }

        else -> throw InternalKSPException(
            "Unexpected psi type",
            this.toLocation(),
            this.javaClass,
        )
    }
}
