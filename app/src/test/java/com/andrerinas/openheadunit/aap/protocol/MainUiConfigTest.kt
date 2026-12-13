package com.andrerinas.openheadunit.aap.protocol

import com.andrerinas.openheadunit.aap.protocol.messages.UpdateUiConfigRequest
import com.andrerinas.openheadunit.aap.protocol.proto.Media
import com.google.protobuf.UnknownFieldSet
import org.junit.Assert.assertEquals
import org.junit.Test

/** #105: the car's screen says it has its own way back, so Android Auto adds no Exit button. */
class MainUiConfigTest {

    /** As the phone reads it: UiConfig field 5, the UI element 4 (Android Auto 18.1). */
    private fun wireElements(config: Media.UiConfig): List<Long> =
        UnknownFieldSet.parseFrom(config.toByteArray()).getField(5).varintList

    /** The picture's place in the frame, as the phone works it out from a UI config. */
    private fun area(config: Media.UiConfig, width: Int, height: Int) = listOf(
        config.margins.left, config.margins.top, width - config.margins.right, height - config.margins.bottom)

    /** The same without one, from the older margin fields (Android Auto 18.1, how it was before #105). */
    private fun areaWithoutConfig(widthMargin: Int, heightMargin: Int, width: Int, height: Int) = listOf(
        widthMargin / 2, (heightMargin + 1) / 2, width - (widthMargin + 1) / 2, height - heightMargin / 2)

    @Test
    fun `the picture keeps its place, odd margins included`() {
        for ((widthMargin, heightMargin) in listOf(0 to 0, 0 to 360, 1 to 361, 240 to 0, 37 to 101)) {
            val config = MainUiConfig.fromVideoMargins(widthMargin, heightMargin)
            assertEquals(
                "margins $widthMargin x $heightMargin",
                areaWithoutConfig(widthMargin, heightMargin, 1920, 1080),
                area(config, 1920, 1080),
            )
            assertEquals(listOf(4L), wireElements(config))
        }
    }

    @Test
    fun `a margin change keeps the car's own way back`() {
        val request = UpdateUiConfigRequest(10, 20, 30, 40).parse(Media.UpdateUiConfigRequest.newBuilder()).build()
        val config = request.uiConfig
        assertEquals(listOf(10, 20, 30, 40), listOf(config.margins.left, config.margins.top, config.margins.right, config.margins.bottom))
        assertEquals(listOf(4L), wireElements(config))
        assertEquals(false, config.hasUiTheme())
    }

    @Test
    fun `it goes in video configuration field 11`() {
        val field = MainUiConfig.videoConfigurationField(0, 360)
        val config = Media.UiConfig.parseFrom(field.getField(11).lengthDelimitedList.single())
        assertEquals(listOf(0, 180, 0, 180), listOf(config.margins.left, config.margins.top, config.margins.right, config.margins.bottom))
        assertEquals(listOf(Media.UiConfig.UiElement.UI_ELEMENT_NATIVE_UI_AFFORDANCE), config.nativeUiElementsList)
    }
}
