package io.flutter.embedding.engine

import io.flutter.embedding.engine.dart.DartExecutor

class FlutterEngine(private val executor: DartExecutor) {
    fun getDartExecutor(): DartExecutor = executor
}
