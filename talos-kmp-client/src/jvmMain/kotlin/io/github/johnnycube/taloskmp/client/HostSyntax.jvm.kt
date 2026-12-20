package io.github.johnnycube.taloskmp.client

import java.text.Normalizer

internal actual fun isNfc(text: String): Boolean = Normalizer.isNormalized(text, Normalizer.Form.NFC)
