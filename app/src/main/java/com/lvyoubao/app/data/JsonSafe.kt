package com.lvyoubao.app.data

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 读服务商 JSON 里的字段值。
 *
 * 别写 `(obj[key] as? JsonPrimitive)?.content`：kotlinx 里 JSON null（[JsonNull]）也是 [JsonPrimitive]，
 * `.content` 返回的是字面量 "null"。DeepSeek 思考模式的流里开头块和每个思考增量都带 `"content": null`，
 * 这么读回答就变成「nullnull…你好」——v0.9.84~0.9.122 那套「模型连吐 null」的补丁治的全是它。
 */

/** 只认字符串字面量；缺失、JSON null、数字、布尔一律算没有 */
internal fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** 字符串字段的值（见 [asString]）；对象本身为空也算没有 */
internal fun JsonObject?.strOrNull(key: String): String? = this?.get(key).asString()

/** 标量字面值：字符串取内容，数字/布尔照抄字面量；缺失和 JSON null 算没有（工具参数这类可能是数字的字段用） */
internal fun JsonElement?.asScalar(): String? = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
