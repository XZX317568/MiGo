package io.flutter.embedding.engine.plugins

import io.flutter.plugin.common.BinaryMessenger

interface FlutterPlugin {
    class FlutterPluginBinding(private val binaryMessenger: BinaryMessenger) {
        fun getBinaryMessenger(): BinaryMessenger = binaryMessenger
    }
}
