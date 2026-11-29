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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.dsp.filter.channelizer.ComplexPolyphaseChannelizerM2;
import io.github.dsheirer.source.SourceException;
import io.github.dsheirer.source.tuner.TunerClass;
import io.github.dsheirer.source.tuner.TunerFactory;
import io.github.dsheirer.source.tuner.TunerType;
import io.github.dsheirer.source.tuner.configuration.TunerConfiguration;
import io.github.dsheirer.source.tuner.pluto.libiio.IioContextInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for the parts of the PlutoSDR tuner that don't require a device.
 */
class PlutoTunerTest
{
    private static final String SERIAL_A = "104473dc599300131300150078f2e8f1e3";
    private static final String SERIAL_B = "1044730a1997001b0700290018c9a3e48b";
    private static final IioContextInfo PLUTO_A = new IioContextInfo("usb:1.7.5",
            "0456:b673 (Analog Devices Inc. PlutoSDR (ADALM-PLUTO)), serial=" + SERIAL_A);
    private static final IioContextInfo PLUTO_B = new IioContextInfo("usb:1.9.5",
            "0456:b673 (Analog Devices Inc. PlutoSDR (ADALM-PLUTO)), serial=" + SERIAL_B);
    private static final IioContextInfo M2K = new IioContextInfo("usb:1.4.5",
            "0456:b672 (Analog Devices Inc. M2k (ADALM-2000)), serial=10447384b904001612002500df1edb6193");
    private static final IioContextInfo NETWORK = new IioContextInfo("ip:192.168.2.1", "192.168.2.1 (Analog Devices PlutoSDR)");

    @Test
    void lookupFindsThePluto()
    {
        assertEquals(TunerClass.PLUTOSDR, TunerClass.lookup((short)0x0456, (short)0xB673));
        assertEquals(TunerClass.UNKNOWN, TunerClass.lookup((short)0x0456, (short)0xB674)); //DFU mode
        assertTrue(TunerClass.PLUTOSDR.isSupportedUsbTuner());
        assertTrue(TunerType.PLUTOSDR.isSupportedUsbTuner());
    }

    @Test
    void scalesTwelveBitSamples()
    {
        short[] samples = {2047, -2048, 1024, 0, 99};

        assertArrayEquals(new float[]{2047f / 2048, -1.0f, 0.5f, 0.0f}, PlutoTunerController.scale(samples, 4));
        //A partial complex sample is dropped
        assertEquals(4, PlutoTunerController.scale(samples, 5).length);
    }

    @Test
    void sampleRatesDivideIntoPolyphaseChannels()
    {
        for(PlutoSampleRate rate : PlutoSampleRate.values())
        {
            int channelCount = ComplexPolyphaseChannelizerM2.getChannelCount(rate.getRate());
            assertEquals(0, channelCount % 2, rate.toString());
            assertTrue((double)rate.getRate() / channelCount >= 25_000.0, rate.toString());
        }
    }

    @Test
    void sampleRatesAreLimitedByTheDevice()
    {
        assertEquals(List.of(PlutoSampleRate.values()), PlutoSampleRate.getRates(2_083_334, 61_440_000));
        assertEquals(PlutoSampleRate.RATE_5_0, PlutoSampleRate.getRates(2_083_334, 5_000_000).getLast());
        assertTrue(PlutoSampleRate.getRates(20_000_000, 61_440_000).isEmpty());
    }

    @Test
    void savedRateIsReducedToASupportedRate()
    {
        List<PlutoSampleRate> rates = PlutoSampleRate.getRates(2_083_334, 61_440_000);

        assertEquals(PlutoSampleRate.RATE_10_0, PlutoSampleRate.getClosest(rates, 61_440_000));
        assertEquals(PlutoSampleRate.RATE_4_0, PlutoSampleRate.getClosest(rates, 4_500_000));
        assertEquals(PlutoSampleRate.RATE_2_5, PlutoSampleRate.getClosest(rates, 1));
    }

    @Test
    void maximumUsbRateDoesNotOverflow()
    {
        assertTrue(PlutoSampleRate.RATE_10_0.getRate() * 32L <= Integer.MAX_VALUE);
    }

    @Test
    void rangesAreParsed()
    {
        IioRange fallback = new IioRange(1, 1, 2);

        assertEquals(new IioRange(70_000_000L, 1, 6_000_000_000L), IioRange.parse("[70000000 1 6000000000]", fallback));
        assertEquals(new IioRange(-3, 1, 71), IioRange.parse(" [-3 1 71]\n", fallback));
        assertEquals(new IioRange(-1, 0, 73), IioRange.parse("[-1.000000 0.250000 73.000000]", fallback));
        assertEquals(fallback, IioRange.parse(null, fallback));
        assertEquals(fallback, IioRange.parse("2083333 1 61440000", fallback));
        assertEquals(fallback, IioRange.parse("[1 2]", fallback));
        assertEquals(fallback, IioRange.parse("[a b c]", fallback));
        assertEquals(fallback, IioRange.parse("[9 1 3]", fallback));
    }

    @Test
    void gainModesAreParsed()
    {
        assertEquals(List.of(PlutoGainMode.values()),
                PlutoGainMode.parseAvailable("manual fast_attack slow_attack hybrid\n"));
        assertEquals(List.of(PlutoGainMode.MANUAL, PlutoGainMode.SLOW_ATTACK),
                PlutoGainMode.parseAvailable("slow_attack manual"));
        assertEquals(List.of(PlutoGainMode.values()), PlutoGainMode.parseAvailable(null));
        assertEquals(PlutoGainMode.FAST_ATTACK, PlutoGainMode.fromValue("fast_attack"));
        assertNull(PlutoGainMode.fromValue("unknown"));
    }

    @Test
    void defaultGainModeIsSlowAttackAgc()
    {
        assertEquals(PlutoGainMode.SLOW_ATTACK, PlutoTunerController.getDefaultGainMode(List.of(PlutoGainMode.values())));
        assertEquals(PlutoGainMode.MANUAL, PlutoTunerController.getDefaultGainMode(List.of(PlutoGainMode.MANUAL)));
    }

    @Test
    void defaultFrequencyIsWithinTheTuningRange()
    {
        assertEquals(PlutoTunerController.FREQUENCY_DEFAULT,
                PlutoTunerController.getDefaultFrequency(70_000_000L, 6_000_000_000L));
        assertEquals(PlutoTunerController.FREQUENCY_DEFAULT,
                PlutoTunerController.getDefaultFrequency(PlutoTunerController.MINIMUM_TUNABLE_FREQUENCY_HZ,
                        PlutoTunerController.MAXIMUM_TUNABLE_FREQUENCY_HZ));
        assertEquals(500_000_000L, PlutoTunerController.getDefaultFrequency(500_000_000L, 600_000_000L));
    }

    @Test
    void serialNumberIsReadFromTheContextDescription()
    {
        assertEquals(SERIAL_A, PLUTO_A.serial());
        assertNull(NETWORK.serial());
        assertTrue(PLUTO_A.isUsb());
        assertFalse(NETWORK.isUsb());
    }

    @Test
    void onlyUsbPlutoContextsAreUsed()
    {
        assertTrue(PlutoTunerController.isPluto(PLUTO_A));
        assertFalse(PlutoTunerController.isPluto(M2K));
        assertFalse(PlutoTunerController.isPluto(NETWORK));
    }

    @Test
    void contextIsFoundBySerialNumber() throws SourceException
    {
        assertEquals(PLUTO_B, PlutoTunerController.findContext(SERIAL_B, List.of(M2K, PLUTO_A, PLUTO_B)));
        assertEquals(PLUTO_B, PlutoTunerController.findContext(SERIAL_B.toUpperCase(), List.of(PLUTO_A, PLUTO_B)));
    }

    @Test
    void contextWithoutSerialIsFoundWhenItIsTheOnlyPluto() throws SourceException
    {
        assertEquals(PLUTO_A, PlutoTunerController.findContext(null, List.of(M2K, PLUTO_A, NETWORK)));
        assertThrows(SourceException.class, () -> PlutoTunerController.findContext(null, List.of(PLUTO_A, PLUTO_B)));
    }

    @Test
    void plutoThatLibiioCantSeeIsAnError()
    {
        assertThrows(SourceException.class, () -> PlutoTunerController.findContext(SERIAL_A, List.of(M2K)));
        assertThrows(SourceException.class, () -> PlutoTunerController.findContext(SERIAL_A, List.of(PLUTO_B)));
        assertThrows(SourceException.class, () -> PlutoTunerController.findContext(null, List.of()));
    }

    @Test
    void configurationSurvivesSerialization() throws Exception
    {
        PlutoTunerConfiguration configuration = new PlutoTunerConfiguration("test");
        configuration.setSampleRate(PlutoSampleRate.RATE_4_0.getRate());
        configuration.setGainMode(PlutoGainMode.MANUAL);
        configuration.setGain(42);
        configuration.setFrequency(851_012_500L);

        ObjectMapper mapper = new ObjectMapper();
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        String json = mapper.writeValueAsString(configuration);
        TunerConfiguration restored = mapper.readValue(json, TunerConfiguration.class);

        PlutoTunerConfiguration pluto = assertInstanceOf(PlutoTunerConfiguration.class, restored);
        assertEquals(TunerType.PLUTOSDR, pluto.getTunerType());
        assertEquals(PlutoSampleRate.RATE_4_0.getRate(), pluto.getSampleRate());
        assertEquals(PlutoGainMode.MANUAL, pluto.getGainMode());
        assertEquals(42, pluto.getGain());
        assertEquals(851_012_500L, pluto.getFrequency());
        assertEquals("test", pluto.getUniqueID());
    }

    @Test
    void newConfigurationIsTunableOnEveryPluto()
    {
        PlutoTunerConfiguration configuration = new PlutoTunerConfiguration("test");

        assertTrue(configuration.getFrequency() >= PlutoTunerController.MINIMUM_TUNABLE_FREQUENCY_HZ);
        assertEquals(PlutoGainMode.DEFAULT, configuration.getGainMode());
        assertEquals(PlutoSampleRate.DEFAULT.getRate(), configuration.getSampleRate());
    }

    @Test
    void factoryCreatesTheConfiguration()
    {
        assertInstanceOf(PlutoTunerConfiguration.class, TunerFactory.getTunerConfiguration(TunerType.PLUTOSDR, "id"));
    }
}
