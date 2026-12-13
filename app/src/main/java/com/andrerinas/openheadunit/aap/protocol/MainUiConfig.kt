package com.andrerinas.openheadunit.aap.protocol

import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.google.protobuf.UnknownFieldSet

/**
 * The UI config of the car's own screen: what the phone is told at the start of a session and on
 * every margin change.
 *
 * It says the car has its own way back to its screens, so Android Auto does not add its Exit
 * button, a small chevron at the top of its bar (#105). The phone adds that button for any car that
 * asks protocol 4.3 or later without saying so, which MG4Link does since it asks 7.0 (2.3.1-beta4);
 * before, it asked 1.7 and the phone kept the button for a list of other cars' head units. Pressing
 * it sends VIDEO_FOCUS_NATIVE, which ends the session.
 *
 * The phone replaces the whole config on an update, so every update carries this too.
 */
object MainUiConfig {

    /** VideoConfiguration field 11, which control.proto does not declare. */
    const val VIDEO_CONFIGURATION_FIELD = 11

    fun withMargins(left: Int, top: Int, right: Int, bottom: Int): Media.UiConfig =
        Media.UiConfig.newBuilder()
            .setMargins(
                Media.Insets.newBuilder()
                    .setLeft(left)
                    .setTop(top)
                    .setRight(right)
                    .setBottom(bottom),
            )
            .addNativeUiElements(Media.UiConfig.UiElement.UI_ELEMENT_NATIVE_UI_AFFORDANCE)
            .build()

    /**
     * Left, top, right and bottom from the older margin fields (3 and 4) of a video configuration,
     * split the way the phone splits those fields: half each side, the odd pixel at the top and on
     * the right. The start of a session and every update use it, so the picture keeps its place.
     */
    fun split(widthMargin: Int, heightMargin: Int): IntArray =
        intArrayOf(widthMargin / 2, (heightMargin + 1) / 2, (widthMargin + 1) / 2, heightMargin / 2)

    /** Once a config is there the phone reads only its margins, so they go in it, split as above. */
    fun fromVideoMargins(widthMargin: Int, heightMargin: Int): Media.UiConfig {
        val (left, top, right, bottom) = split(widthMargin, heightMargin)
        return withMargins(left, top, right, bottom)
    }

    fun videoConfigurationField(widthMargin: Int, heightMargin: Int): UnknownFieldSet =
        UnknownFieldSet.newBuilder()
            .addField(
                VIDEO_CONFIGURATION_FIELD,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(fromVideoMargins(widthMargin, heightMargin).toByteString())
                    .build(),
            )
            .build()
}
