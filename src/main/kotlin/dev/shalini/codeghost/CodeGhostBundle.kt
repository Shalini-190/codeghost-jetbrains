package dev.shalini.codeghost

import com.intellij.DynamicBundle
import org.jetbrains.annotations.PropertyKey

private const val BUNDLE = "messages.CodeGhostBundle"

object CodeGhostBundle {
    private val bundle = DynamicBundle(CodeGhostBundle::class.java, BUNDLE)

    operator fun get(
        @PropertyKey(resourceBundle = BUNDLE) key: String,
        vararg params: Any
    ): String = bundle.getMessage(key, *params)
}
