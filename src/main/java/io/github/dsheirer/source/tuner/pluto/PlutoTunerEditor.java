/*
 * *****************************************************************************
 * Copyright (C) 2014-2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.source.tuner.pluto;

import io.github.dsheirer.settings.Settings;
import io.github.dsheirer.source.tuner.manager.DiscoveredTuner;
import io.github.dsheirer.source.tuner.manager.TunerManager;
import io.github.dsheirer.source.tuner.ui.GainSlider;
import io.github.dsheirer.source.tuner.ui.TunerEditor;
import io.github.dsheirer.source.tuner.ui.TunerSection;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Tooltip;

/**
 * PlutoSDR tuner editor
 */
public class PlutoTunerEditor extends TunerEditor<PlutoTuner, PlutoTunerConfiguration>
{
    private static final String SAMPLE_RATE_TOOLTIP = "Select a sample rate for the tuner.  Rates above 6 MHz may " +
            "drop samples, depending on the computer and USB controller.";
    private static final String GAIN_TOOLTIP = "Manual receive gain.  Select the Manual gain mode to use it.";
    private ComboBox<PlutoSampleRate> mSampleRateCombo;
    private ComboBox<PlutoGainMode> mGainModeCombo;
    private GainSlider mGainSlider;

    /**
     * Constructs an instance
     * @param settings for wide-band recordings
     * @param tunerManager for saving tuner configuration
     * @param discoveredTuner for the optionally usable PlutoSDR tuner and controller
     */
    public PlutoTunerEditor(Settings settings, TunerManager tunerManager, DiscoveredTuner discoveredTuner)
    {
        super(settings, tunerManager, discoveredTuner);
        init();
        refresh();
    }

    @Override
    public long getMinimumTunableFrequency()
    {
        return hasTuner() ? getTuner().getController().getMinimumTunableFrequency() :
                PlutoTunerController.MINIMUM_TUNABLE_FREQUENCY_HZ;
    }

    @Override
    public long getMaximumTunableFrequency()
    {
        return hasTuner() ? getTuner().getController().getMaximumTunableFrequency() :
                PlutoTunerController.MAXIMUM_TUNABLE_FREQUENCY_HZ;
    }

    private void init()
    {
        getTuningSection().addRow("Sample Rate", getSampleRateCombo());

        TunerSection gain = addSection("Gain");
        gain.addRow("Mode", getGainModeCombo());
        gain.addRow("Gain", getGainSlider());
    }

    @Override
    protected void tunerStatusUpdated()
    {
        if(hasStartedTuner())
        {
            PlutoTunerController controller = getTuner().getController();
            getSampleRateCombo().getItems().setAll(controller.getSampleRates());
            getSampleRateCombo().setValue(controller.getPlutoSampleRate());
            getSampleRateCombo().setDisable(controller.isLockedSampleRate());
            getGainModeCombo().getItems().setAll(controller.getGainModes());
            getGainModeCombo().setValue(controller.getGainMode());
            getGainModeCombo().setDisable(false);
            getGainSlider().setValue(controller.getGain());
            updateGainSlider();
        }
        else
        {
            getSampleRateCombo().getItems().clear();
            getSampleRateCombo().setDisable(true);
            getGainModeCombo().getItems().clear();
            getGainModeCombo().setDisable(true);
            getGainSlider().setDisable(true);
        }
    }

    /**
     * Indicates if the tuner is started, which is when the controller knows the gain mode.
     */
    private boolean hasStartedTuner()
    {
        return hasTuner() && getTuner().getController().getGainMode() != null;
    }

    /**
     * Enables the gain slider only in manual gain mode, since the AGC modes set the gain themselves.
     */
    private void updateGainSlider()
    {
        getGainSlider().setDisable(!hasStartedTuner() || getGainModeCombo().getValue() != PlutoGainMode.MANUAL);
    }

    private ComboBox<PlutoSampleRate> getSampleRateCombo()
    {
        if(mSampleRateCombo == null)
        {
            mSampleRateCombo = new ComboBox<>();
            mSampleRateCombo.setMaxWidth(Double.MAX_VALUE);
            mSampleRateCombo.setDisable(true);
            mSampleRateCombo.setTooltip(new Tooltip(SAMPLE_RATE_TOOLTIP));
            mSampleRateCombo.setOnAction(e -> {
                PlutoSampleRate rate = mSampleRateCombo.getValue();

                if(hasTuner() && !isLoading() && rate != null &&
                    applyToTuner("sample rate [" + rate + "]", () -> getTuner().getController().setSampleRate(rate)))
                {
                    adjustForSampleRate(rate.getRate());
                    save();
                }
            });
        }

        return mSampleRateCombo;
    }

    private ComboBox<PlutoGainMode> getGainModeCombo()
    {
        if(mGainModeCombo == null)
        {
            mGainModeCombo = new ComboBox<>();
            mGainModeCombo.setMaxWidth(Double.MAX_VALUE);
            mGainModeCombo.setDisable(true);
            mGainModeCombo.setTooltip(new Tooltip("Gain control: manual, or automatic gain control (AGC) with a slow " +
                    "attack for steady signals (default), a fast attack for bursty signals, or hybrid"));
            mGainModeCombo.setOnAction(e -> {
                PlutoGainMode mode = mGainModeCombo.getValue();

                if(hasTuner() && !isLoading() && mode != null &&
                    applyToTuner("gain mode [" + mode + "]", () -> getTuner().getController().setGainMode(mode)))
                {
                    save();
                }

                updateGainSlider();
            });
        }

        return mGainModeCombo;
    }

    private GainSlider getGainSlider()
    {
        if(mGainSlider == null)
        {
            mGainSlider = new GainSlider(PlutoTunerController.GAIN_MINIMUM, PlutoTunerController.GAIN_MAXIMUM,
                    PlutoTunerController.GAIN_DEFAULT);
            mGainSlider.setDisable(true);
            mGainSlider.setTooltip(GAIN_TOOLTIP);
            mGainSlider.setFormatter(value -> value + " dB");
            mGainSlider.setOnChange(gain -> {
                if(hasTuner() && !isLoading() &&
                    applyToTuner("gain", () -> getTuner().getController().setGain(gain)))
                {
                    save();
                }
            });
        }

        return mGainSlider;
    }

    @Override
    public void save()
    {
        if(hasConfiguration() && !isLoading())
        {
            PlutoTunerConfiguration config = getConfiguration();
            saveCommonSettings(config);

            if(getSampleRateCombo().getValue() instanceof PlutoSampleRate rate)
            {
                config.setSampleRate(rate.getRate());
            }

            if(getGainModeCombo().getValue() instanceof PlutoGainMode mode)
            {
                config.setGainMode(mode);
            }

            config.setGain(getGainSlider().getValue());
            saveConfiguration();
        }
    }

    @Override
    protected void tunerLockStateUpdated(boolean locked)
    {
        getSampleRateCombo().setDisable(!hasStartedTuner() || locked);
        getSampleRateCombo().setTooltip(new Tooltip(locked ? "Sample rate is locked.  Disable decoding channels " +
                "to unlock." : SAMPLE_RATE_TOOLTIP));
    }

    @Override
    protected String getTunerInfo()
    {
        if(!hasStartedTuner())
        {
            return null;
        }

        PlutoDeviceInformation info = getTuner().getController().getDeviceInfo();
        StringBuilder sb = new StringBuilder();
        sb.append("<html><h3>PlutoSDR Tuner</h3>");
        sb.append("<b>Model: </b>").append(info.model()).append("<br>");
        sb.append("<b>Serial: </b>").append(info.serial()).append("<br>");
        sb.append("<b>Transceiver: </b>").append(info.chip()).append("<br>");
        sb.append("<b>Firmware: </b>").append(info.firmware()).append("<br>");
        sb.append("<b>Connection: </b>").append(info.uri()).append("<br>");
        sb.append("<b>libiio: </b>").append(info.library()).append("<br>");
        return sb.toString();
    }
}
