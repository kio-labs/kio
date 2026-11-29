/*
 * Copyright 2017-2023 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENCE file.
 */

/*
 * Copyright (C) 2017 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package kio.async

import kotlinx.io.Buffer
import kotlinx.io.DelicateIoApi
import kotlinx.io.InternalIoApi
import kotlinx.io.indexOf
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind.EXACTLY_ONCE
import kotlin.contracts.contract

@OptIn(DelicateIoApi::class)
suspend fun AsyncSink.writeString(string: String, startIndex: Int = 0, endIndex: Int = string.length) {
    checkBounds(string.length, startIndex, endIndex)

    writeToInternalBuffer {
        it.writeString(string, startIndex, endIndex)
    }
}

@OptIn(InternalIoApi::class)
public suspend fun AsyncSource.readString(byteCount: Long): String {
    require(byteCount)
    return buffer.readString(byteCount)
}

public suspend fun AsyncSource.readString(): String {
    request(Long.MAX_VALUE) // Request all data
    return buffer.readString()
}

@DelicateIoApi
@OptIn(InternalIoApi::class, ExperimentalContracts::class)
suspend inline fun AsyncSink.writeToInternalBuffer(lambda: (Buffer) -> Unit) {
    contract {
        callsInPlace(lambda, EXACTLY_ONCE)
    }
    lambda(this.buffer)
    this.hintEmit()
}

@OptIn(InternalIoApi::class)
public suspend fun AsyncSource.readLine(): String? {
    if (!request(1)) return null

    var lfIndex = this.indexOf('\n'.code.toByte())
    return when (lfIndex) {
        -1L -> readString()
        0L -> {
            skip(1)
            ""
        }

        else -> {
            var skipBytes = 1
            if (buffer[lfIndex - 1] == '\r'.code.toByte()) {
                lfIndex -= 1
                skipBytes += 1
            }
            val string = readString(lfIndex)
            skip(skipBytes.toLong())
            string
        }
    }
}

public suspend fun AsyncSource.indexOf(byte: Byte, startIndex: Long = 0L, endIndex: Long = Long.MAX_VALUE): Long {
    require(startIndex in 0..endIndex) {
        if (endIndex < 0) {
            "startIndex ($startIndex) and endIndex ($endIndex) should be non negative"
        } else {
            "startIndex ($startIndex) is not within the range [0..endIndex($endIndex))"
        }
    }
    if (startIndex == endIndex) return -1L

    var offset = startIndex
    while (offset < endIndex && request(offset + 1)) {
        val idx = buffer.indexOf(byte, offset, minOf(endIndex, buffer.size))
        if (idx != -1L) {
            return idx
        }
        offset = buffer.size
    }
    return -1L
}

/**
 * Returns the number of bytes used to encode the slice of `string` as UTF-8 when using
 */
fun String.utf8Size(beginIndex: Int = 0, endIndex: Int = length): Long {
    require(beginIndex >= 0) { "beginIndex < 0: $beginIndex" }
    require(endIndex >= beginIndex) { "endIndex < beginIndex: $endIndex < $beginIndex" }
    require(endIndex <= length) { "endIndex > string.length: $endIndex > $length" }

    var result = 0L
    var i = beginIndex
    while (i < endIndex) {
        val c = this[i].code

        if (c < 0x80) {
            // A 7-bit character with 1 byte.
            result++
            i++
        } else if (c < 0x800) {
            // An 11-bit character with 2 bytes.
            result += 2
            i++
        } else if (c < 0xd800 || c > 0xdfff) {
            // A 16-bit character with 3 bytes.
            result += 3
            i++
        } else {
            val low = if (i + 1 < endIndex) this[i + 1].code else 0
            if (c > 0xdbff || low < 0xdc00 || low > 0xdfff) {
                // A malformed surrogate, which yields '?'.
                result++
                i++
            } else {
                // A 21-bit character with 4 bytes.
                result += 4
                i += 2
            }
        }
    }

    return result
}