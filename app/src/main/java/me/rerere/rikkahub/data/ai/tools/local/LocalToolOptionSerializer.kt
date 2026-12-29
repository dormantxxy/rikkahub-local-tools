package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * 宽容的 LocalToolOption 列表序列化器。
 *
 * 读取到当前版本不认识的工具类型（例如其它分支写入的 "browser"）时直接忽略该项，
 * 而不是抛 SerializationException 让整个助手/设置反序列化失败，导致启动直接崩溃。
 */
object LenientLocalToolOptionListSerializer : KSerializer<List<LocalToolOption>> {
    private val delegate = ListSerializer(LocalToolOption.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<LocalToolOption>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<LocalToolOption> {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        val element = decoder.decodeJsonElement()
        val array = element as? JsonArray ?: return emptyList()
        val serializer = LocalToolOption.serializer()
        return array.mapNotNull { item ->
            runCatching { decoder.json.decodeFromJsonElement(serializer, item) }.getOrNull()
        }
    }
}

/** 可空版本：null 保持 null；数组里未知类型（其他分支新增的工具）丢弃，专家 localTools 用 */
object LenientNullableLocalToolOptionListSerializer : KSerializer<List<LocalToolOption>?> {
    private val delegate = LenientLocalToolOptionListSerializer

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<LocalToolOption>?) {
        if (value == null) encoder.encodeNull() else delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<LocalToolOption>? {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        val element = decoder.decodeJsonElement()
        if (element is JsonNull) return null
        val array = element as? JsonArray ?: return null
        val serializer = LocalToolOption.serializer()
        return array.mapNotNull { item ->
            runCatching { decoder.json.decodeFromJsonElement(serializer, item) }.getOrNull()
        }
    }
}
