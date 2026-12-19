package `is`.xyz.mpv

import android.preference.PreferenceManager
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import `is`.xyz.mpv.databinding.DialogVideoSettingsBinding
import kotlin.math.roundToInt

internal class VideoSettingsDialog(private val player: MPVView) {

    private lateinit var binding: DialogVideoSettingsBinding

    fun buildView(layoutInflater: LayoutInflater): View {
        binding = DialogVideoSettingsBinding.inflate(layoutInflater)
        val context = layoutInflater.context
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)

        setupSeekBar(binding.brightnessSeekBar, binding.brightnessValue, "brightness")
        setupSeekBar(binding.contrastSeekBar, binding.contrastValue, "contrast")
        setupSeekBar(binding.gammaSeekBar, binding.gammaValue, "gamma")
        setupSeekBar(binding.saturationSeekBar, binding.saturationValue, "saturation")

        val initialPeak = (MPVLib.getPropertyString("target-peak")?.toDoubleOrNull()?.roundToInt()
            ?: prefs.getInt("hdr_target_peak", 100)).coerceIn(50, 250)
        updateHdrPeakUI(initialPeak)
        binding.hdrPeakSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val peak = (250 - progress).coerceIn(50, 250)
                MPVLib.setPropertyString("target-peak", peak.toString())
                binding.hdrPeakValue.text = "${peak} nits"
                if (fromUser) {
                    prefs.edit().putInt("hdr_target_peak", peak).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val curves = listOf(
            "spline" to "Spline",
            "reinhard" to "Reinhard",
            "bt.2390" to "BT.2390",
            "mobius" to "Mobius"
        )
        var selectedCurve = MPVLib.getPropertyString("tone-mapping")?.takeIf { it.isNotBlank() && it != "auto" }
            ?: prefs.getString("hdr_tone_mapping", "spline")
            ?: "spline"

        fun renderCurveButtons() {
            binding.toneMappingRow.removeAllViews()
            val dp4 = (4 * context.resources.displayMetrics.density).roundToInt()
            for ((value, label) in curves) {
                val isSelected = value == selectedCurve
                val btn = Button(context, null, androidx.appcompat.R.attr.buttonStyleSmall).apply {
                    text = label
                    isAllCaps = false
                    textSize = 12f
                    setPadding(dp4 * 2, dp4, dp4 * 2, dp4)
                    setBackgroundResource(if (isSelected) R.drawable.pill_button_selected else R.drawable.pill_button)
                    setTextColor(if (isSelected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(dp4, 0, dp4, 0)
                    }
                    setOnClickListener {
                        selectedCurve = value
                        MPVLib.setPropertyString("tone-mapping", value)
                        prefs.edit().putString("hdr_tone_mapping", value).apply()
                        renderCurveButtons()
                    }
                }
                binding.toneMappingRow.addView(btn)
            }
        }
        renderCurveButtons()

        binding.resetVideoBtn.setOnClickListener {
            binding.brightnessSeekBar.progress = 100
            binding.contrastSeekBar.progress = 100
            binding.gammaSeekBar.progress = 100
            binding.saturationSeekBar.progress = 100

            updateHdrPeakUI(100)
            MPVLib.setPropertyString("target-peak", "100")
            selectedCurve = "spline"
            MPVLib.setPropertyString("tone-mapping", "spline")
            prefs.edit()
                .putInt("hdr_target_peak", 100)
                .putString("hdr_tone_mapping", "spline")
                .apply()
            renderCurveButtons()
        }

        return binding.root
    }

    private fun updateHdrPeakUI(peak: Int) {
        val clamped = peak.coerceIn(50, 250)
        binding.hdrPeakSeekBar.progress = 250 - clamped
        binding.hdrPeakValue.text = "${clamped} nits"
    }

    private fun setupSeekBar(seekBar: SeekBar, textView: TextView, property: String) {
        val initialValue = MPVLib.getPropertyInt(property) ?: 0
        seekBar.progress = initialValue + 100
        textView.text = initialValue.toString()

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(p0: SeekBar?, progress: Int, p2: Boolean) {
                val value = progress - 100
                MPVLib.setPropertyInt(property, value)
                textView.text = value.toString()
            }

            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })
    }
}
