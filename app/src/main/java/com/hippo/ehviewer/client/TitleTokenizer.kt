/*
 * Copyright 2026 EhViewer
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.client

import com.hippo.ehviewer.client.data.GalleryInfo
import java.text.BreakIterator
import java.util.Locale

object TitleTokenizer {
    private val BRACKET_PAIRS = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '（' to '）',
        '【' to '】',
        '「' to '」',
        '『' to '』',
        '《' to '》',
        '〈' to '〉',
        '〔' to '〕',
        '［' to '］',
        '｛' to '｝',
        '<' to '>',
    )

    private val CLOSING_BRACKETS = BRACKET_PAIRS.values.toSet()

    // Keep '_' and '-' intact inside tokens; split only on whitespace and major separators.
    private val PLAIN_SPLIT_REGEX = Regex("""[\s|/／、，,。；;：:]+""")

    fun tokenize(info: GalleryInfo): List<String> {
        val result = LinkedHashSet<String>()
        val primary = EhUtils.getSuitableTitle(info)
        if (primary.isNotBlank()) {
            result.addAll(tokenize(primary))
        }
        val enTitle = info.title
        if (!enTitle.isNullOrBlank() && enTitle != primary) {
            result.addAll(tokenize(enTitle))
        }
        val jpTitle = info.titleJpn
        if (!jpTitle.isNullOrBlank() && jpTitle != primary && jpTitle != enTitle) {
            result.addAll(tokenize(jpTitle))
        }
        return result.toList()
    }

    fun tokenize(title: String): List<String> {
        val result = LinkedHashSet<String>()
        collectTokens(title, result)
        return result.toList()
    }

    private fun collectTokens(input: String, result: MutableSet<String>) {
        if (input.isBlank()) return
        val plainBuffer = StringBuilder()
        var index = 0
        val length = input.length

        while (index < length) {
            val ch = input[index]
            val expectedClose = BRACKET_PAIRS[ch]
            if (expectedClose != null) {
                val closeIndex = findMatchingCloseBracket(input, index)
                if (closeIndex > index) {
                    if (plainBuffer.isNotEmpty()) {
                        tokenizePlainSegment(plainBuffer.toString(), result)
                        plainBuffer.setLength(0)
                    }
                    val fullBracketToken = input.substring(index, closeIndex + 1).trim()
                    if (fullBracketToken.isNotEmpty()) {
                        result.add(fullBracketToken)
                    }
                    val inner = input.substring(index + 1, closeIndex)
                    collectInnerBracketTokens(inner, result)
                    index = closeIndex + 1
                    continue
                }
            }
            plainBuffer.append(ch)
            index++
        }

        if (plainBuffer.isNotEmpty()) {
            tokenizePlainSegment(plainBuffer.toString(), result)
        }
    }

    private fun findMatchingCloseBracket(input: String, openIndex: Int): Int {
        val stack = ArrayDeque<Char>()
        val firstClose = BRACKET_PAIRS[input[openIndex]] ?: return -1
        stack.addLast(firstClose)
        for (i in openIndex + 1 until input.length) {
            val c = input[i]
            val nestedClose = BRACKET_PAIRS[c]
            if (nestedClose != null) {
                stack.addLast(nestedClose)
            } else if (c in CLOSING_BRACKETS && stack.isNotEmpty() && stack.last() == c) {
                stack.removeLast()
                if (stack.isEmpty()) {
                    return i
                }
            }
        }
        return -1
    }

    private fun collectInnerBracketTokens(inner: String, result: MutableSet<String>) {
        if (inner.isBlank()) return
        val remainder = StringBuilder()
        var index = 0
        val length = inner.length

        while (index < length) {
            val ch = inner[index]
            if (BRACKET_PAIRS.containsKey(ch)) {
                val closeIndex = findMatchingCloseBracket(inner, index)
                if (closeIndex > index) {
                    val nestedFull = inner.substring(index, closeIndex + 1).trim()
                    if (nestedFull.isNotEmpty()) {
                        result.add(nestedFull)
                    }
                    collectInnerBracketTokens(inner.substring(index + 1, closeIndex), result)
                    remainder.append(' ')
                    index = closeIndex + 1
                    continue
                }
            }
            remainder.append(ch)
            index++
        }

        val remainingText = remainder.toString()
        if (remainingText.isNotBlank()) {
            tokenizePlainSegment(remainingText, result)
        }
    }

    private fun tokenizePlainSegment(segment: String, result: MutableSet<String>) {
        val parts = segment.split(PLAIN_SPLIT_REGEX)
        for (rawPart in parts) {
            val part = rawPart.trim()
            if (part.isEmpty()) continue
            result.add(part)
            if (part.length > 2 && containsCjk(part)) {
                addCjkSubTokens(part, result)
            }
        }
    }

    private fun addCjkSubTokens(text: String, result: MutableSet<String>) {
        val iterator = BreakIterator.getWordInstance(Locale.JAPANESE)
        iterator.setText(text)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val word = text.substring(start, end).trim()
            if (word.length >= 2 && word != text && containsWordChar(word)) {
                result.add(word)
            }
            start = end
            end = iterator.next()
        }
    }

    private fun containsCjk(text: String): Boolean {
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS ||
                block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
            ) {
                return true
            }
        }
        return false
    }

    private fun containsWordChar(text: String): Boolean = text.any { it.isLetterOrDigit() }
}
