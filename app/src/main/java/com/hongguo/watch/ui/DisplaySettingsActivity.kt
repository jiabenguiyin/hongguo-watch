package com.hongguo.watch.ui

import android.os.Bundle
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.hongguo.watch.ui.WatchDisplaySettings.ScaleMode
import com.hongguo.watch.R
import com.hongguo.watch.databinding.ActivityDisplaySettingsBinding
import kotlin.math.roundToInt

class DisplaySettingsActivity : WatchDisplayActivity() {
    override val useSafeControls: Boolean = true
    private lateinit var binding: ActivityDisplaySettingsBinding
    private lateinit var current: WatchDisplaySettings
    private lateinit var initial: WatchDisplaySettings
    private var maximumScale = WatchDisplaySettings.MAX_SCALE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initial = WatchDisplaySettings.load(this)
        val metrics = applicationContext.resources.displayMetrics
        val bounds = WatchUi.windowSize(this)
        maximumScale = WatchDisplaySettings.maximumScalePercent(
            metrics.densityDpi,
            minOf(bounds.x, bounds.y),
        )
        current = WatchDisplaySettings(
            scaleMode = ScaleMode.entries.firstOrNull {
                it.name == savedInstanceState?.getString("scaleMode")
            } ?: initial.scaleMode,
            scalePercent = (savedInstanceState?.getInt("scale") ?: initial.scalePercent)
                .coerceIn(WatchDisplaySettings.MIN_SCALE, maximumScale),
            textPercent = savedInstanceState?.getInt("text") ?: initial.textPercent,
            horizontalPercent = savedInstanceState?.getInt("horizontal") ?: initial.horizontalPercent,
            verticalPercent = savedInstanceState?.getInt("vertical") ?: initial.verticalPercent,
            shape = WatchDisplaySettings.Shape.entries.firstOrNull {
                it.name == savedInstanceState?.getString("shape")
            } ?: initial.shape,
        )
        binding = ActivityDisplaySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(binding.displayRoot, topChrome = binding.displayToolbar, bottomChrome = binding.saveButton)
        WatchToolbarClock(this, binding.toolbarClock)
        binding.backButton.setOnClickListener { finish() }
        binding.scaleAuto.setOnClickListener { setScaleMode(ScaleMode.AUTO) }
        binding.scaleSystem.setOnClickListener { setScaleMode(ScaleMode.SYSTEM) }
        binding.scaleManual.setOnClickListener { setScaleMode(ScaleMode.MANUAL) }
        binding.shapeAuto.setOnClickListener { setShape(WatchDisplaySettings.Shape.AUTO) }
        binding.shapeRound.setOnClickListener { setShape(WatchDisplaySettings.Shape.ROUND) }
        binding.shapeRectangle.setOnClickListener { setShape(WatchDisplaySettings.Shape.RECTANGLE) }
        val step = WatchDisplaySettings.SIZE_STEP
        setupSlider(binding.scaleSlider, (maximumScale - WatchDisplaySettings.MIN_SCALE) / step) {
            current = current.copy(scalePercent = WatchDisplaySettings.MIN_SCALE + it * step)
        }
        setupSlider(binding.textSlider, (WatchDisplaySettings.MAX_TEXT - WatchDisplaySettings.MIN_TEXT) / step) {
            current = current.copy(textPercent = WatchDisplaySettings.MIN_TEXT + it * step)
        }
        setupSlider(binding.horizontalSlider, WatchDisplaySettings.MAX_MARGIN + 1) {
            current = current.copy(horizontalPercent = it - 1)
        }
        setupSlider(binding.verticalSlider, WatchDisplaySettings.MAX_MARGIN + 1) {
            current = current.copy(verticalPercent = it - 1)
        }
        binding.resetButton.setOnClickListener {
            current = WatchDisplaySettings()
            refreshControls()
        }
        binding.saveButton.setOnClickListener {
            current.save(this)
            finish()
        }
        binding.previewArea.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) refreshPreview()
        }
        refreshControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("scaleMode", current.scaleMode.name)
        outState.putInt("scale", current.scalePercent)
        outState.putInt("text", current.textPercent)
        outState.putInt("horizontal", current.horizontalPercent)
        outState.putInt("vertical", current.verticalPercent)
        outState.putString("shape", current.shape.name)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    private fun setScaleMode(mode: ScaleMode) {
        current = current.copy(scaleMode = mode)
        refreshControls()
    }

    private fun setShape(shape: WatchDisplaySettings.Shape) {
        current = current.copy(shape = shape)
        refreshControls()
    }

    private fun setupSlider(slider: SeekBar, maximum: Int, update: (Int) -> Unit) {
        slider.max = maximum
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                update(progress)
                refreshControls()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun refreshControls() {
        val mode = current.scaleMode
        val manual = mode == ScaleMode.MANUAL
        binding.scaleSlider.isVisible = manual
        binding.scaleDpi.text = getString(
            R.string.watch_scale_dpi,
            applicationContext.resources.displayMetrics.densityDpi,
            current.layoutDensityDpi(applicationContext),
        )
        binding.scaleExplanation.setText(
            when (mode) {
                ScaleMode.AUTO -> R.string.watch_scale_auto_note
                ScaleMode.SYSTEM -> R.string.watch_scale_system_note
                ScaleMode.MANUAL -> R.string.watch_scale_manual_note
            },
        )
        binding.scaleSlider.progress = (current.scalePercent - WatchDisplaySettings.MIN_SCALE) / WatchDisplaySettings.SIZE_STEP
        binding.textSlider.progress = (current.textPercent - WatchDisplaySettings.MIN_TEXT) / WatchDisplaySettings.SIZE_STEP
        binding.horizontalSlider.progress = current.horizontalPercent + 1
        binding.verticalSlider.progress = current.verticalPercent + 1
        binding.scaleValue.text = if (manual) getString(R.string.display_scale_value, current.scalePercent)
            else getString(R.string.watch_scale_mode)
        binding.textValue.text = getString(R.string.display_text_value, current.textPercent)
        binding.horizontalValue.text = getString(R.string.display_horizontal_value, marginLabel(current.horizontalPercent))
        binding.verticalValue.text = getString(R.string.display_vertical_value, marginLabel(current.verticalPercent))
        listOf(
            binding.scaleAuto to (mode == ScaleMode.AUTO),
            binding.scaleSystem to (mode == ScaleMode.SYSTEM),
            binding.scaleManual to manual,
            binding.shapeAuto to (current.shape == WatchDisplaySettings.Shape.AUTO),
            binding.shapeRound to (current.shape == WatchDisplaySettings.Shape.ROUND),
            binding.shapeRectangle to (current.shape == WatchDisplaySettings.Shape.RECTANGLE),
        ).forEach { (view, selected) ->
            view.isSelected = selected
            view.paint.isFakeBoldText = selected
        }
        refreshPreview()
    }

    private fun marginLabel(value: Int): String = if (value < 0) {
        getString(R.string.display_auto_margin)
    } else {
        getString(R.string.display_margin_percent, value)
    }

    private fun refreshPreview() {
        val area = binding.previewArea
        if (area.width <= 0 || area.height <= 0) return
        val bounds = WatchUi.windowSize(this)
        val density = current.layoutDensityDpi(applicationContext)
        val layoutDensity = density / 160f
        val round = current.useRoundLayout(WatchUi.isRoundScreen(this))
        val inset = WatchDisplayGeometry.preferredInsets(
            bounds.x, bounds.y, layoutDensity, layoutDensity,
            round, WatchUi.isCompactWatch(this), current.horizontalPercent, current.verticalPercent,
        )
        val horizontal = (area.width * inset.horizontal.toFloat() / bounds.x.coerceAtLeast(1)).roundToInt()
        val top = (area.height * inset.top.toFloat() / bounds.y.coerceAtLeast(1)).roundToInt()
        val bottom = (area.height * inset.vertical.toFloat() / bounds.y.coerceAtLeast(1)).roundToInt()
        if (area.paddingLeft != horizontal || area.paddingTop != top || area.paddingBottom != bottom) {
            area.setPadding(horizontal, top, horizontal, bottom)
        }
        val outline = area.background as? GradientDrawable ?: GradientDrawable().apply {
            setColor(ContextCompat.getColor(this@DisplaySettingsActivity, R.color.bg_elevated))
            area.background = this
        }
        outline.cornerRadius = if (round) area.height / 2f else WatchUi.dp(this, 12f).toFloat()
        area.clipToOutline = true
        val sizeFactor = density / resources.displayMetrics.densityDpi.toFloat() * current.textPercent / 100f
        binding.previewTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.watch_title) * sizeFactor)
        binding.previewBody.setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.watch_meta) * sizeFactor)
    }
}
