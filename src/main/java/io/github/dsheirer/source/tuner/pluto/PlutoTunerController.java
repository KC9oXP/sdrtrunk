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

import io.github.dsheirer.buffer.FloatNativeBuffer;
import io.github.dsheirer.buffer.INativeBuffer;
import io.github.dsheirer.libusb.LibUsb;
import io.github.dsheirer.libusb.UsbContext;
import io.github.dsheirer.libusb.UsbDeviceHandle;
import io.github.dsheirer.libusb.UsbDeviceInfo;
import io.github.dsheirer.libusb.UsbException;
import io.github.dsheirer.sample.Listener;
import io.github.dsheirer.source.SourceException;
import io.github.dsheirer.source.tuner.ITunerErrorListener;
import io.github.dsheirer.source.tuner.TunerController;
import io.github.dsheirer.source.tuner.TunerType;
import io.github.dsheirer.source.tuner.configuration.TunerConfiguration;
import io.github.dsheirer.source.tuner.manager.UsbDeviceLookup;
import io.github.dsheirer.source.tuner.pluto.libiio.IioBuffer;
import io.github.dsheirer.source.tuner.pluto.libiio.IioChannel;
import io.github.dsheirer.source.tuner.pluto.libiio.IioContext;
import io.github.dsheirer.source.tuner.pluto.libiio.IioContextInfo;
import io.github.dsheirer.source.tuner.pluto.libiio.IioDevice;
import io.github.dsheirer.source.tuner.pluto.libiio.IioException;
import io.github.dsheirer.source.tuner.pluto.libiio.LibIio;
import io.github.dsheirer.util.ThreadPool;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Analog Devices ADALM-PLUTO (PlutoSDR) tuner controller, implemented with the libiio library.
 *
 * The tuner is discovered with LibUsb at a USB bus and port, like all other USB tuners, however libiio owns the USB
 * device and its transfers.  The libiio USB context is found by the USB serial number of the device at the bus and
 * port.  When the serial number can't be read, the context is used when it is the only PlutoSDR that libiio can see.
 *
 * The AD9363 receive chain is controlled through the ad9361-phy device: the RX local oscillator (altvoltage0
 * frequency), the sample rate and analog filter bandwidth (voltage0 sampling_frequency and rf_bandwidth) and the gain
 * (voltage0 gain_control_mode and hardwaregain).  Samples stream from the cf-ad9361-lpc device as interleaved 16-bit
 * I and Q values, which hold the 12-bit ADC samples.  The AD9363 tracks and removes DC offset and IQ imbalance itself.
 *
 * Only the receive path is used.  The Pluto's transmitter is left as it is.
 */
public class PlutoTunerController extends TunerController
{
    private static final Logger mLog = LoggerFactory.getLogger(PlutoTunerController.class);
    public static final int USB_VENDOR_ID = 0x0456;
    public static final int USB_PRODUCT_ID = 0xB673;
    //Specified AD9363 range.  Most Plutos report the AD9364 range (70 MHz to 6 GHz) instead, which the controller reads
    //from the device when it starts.
    public static final long MINIMUM_TUNABLE_FREQUENCY_HZ = 325_000_000L;
    public static final long MAXIMUM_TUNABLE_FREQUENCY_HZ = 3_800_000_000L;
    public static final long FREQUENCY_DEFAULT = 433_920_000L;
    //Gain range that's valid across the AD9363 frequency range (the full range is -1 to 73 dB below 1.3 GHz, and -3 to
    //71 dB above it)
    public static final int GAIN_MINIMUM = 0;
    public static final int GAIN_MAXIMUM = 71;
    public static final int GAIN_DEFAULT = 50;
    static final String PHY_DEVICE = "ad9361-phy";
    static final String RX_DEVICE = "cf-ad9361-lpc";
    static final String LO_CHANNEL = "altvoltage0";
    static final String RX_CHANNEL = "voltage0";
    static final String I_CHANNEL = "voltage0";
    static final String Q_CHANNEL = "voltage1";
    static final String ATTRIBUTE_FREQUENCY = "frequency";
    static final String ATTRIBUTE_FREQUENCY_AVAILABLE = "frequency_available";
    static final String ATTRIBUTE_SAMPLE_RATE = "sampling_frequency";
    static final String ATTRIBUTE_SAMPLE_RATE_AVAILABLE = "sampling_frequency_available";
    static final String ATTRIBUTE_BANDWIDTH = "rf_bandwidth";
    static final String ATTRIBUTE_GAIN_MODE = "gain_control_mode";
    static final String ATTRIBUTE_GAIN_MODE_AVAILABLE = "gain_control_mode_available";
    static final String ATTRIBUTE_GAIN = "hardwaregain";
    private static final IioRange DEFAULT_FREQUENCY_RANGE = new IioRange(MINIMUM_TUNABLE_FREQUENCY_HZ, 1,
            MAXIMUM_TUNABLE_FREQUENCY_HZ);
    //Without a decimating FIR filter, the AD9363 sample rate range is 25/12 MHz to 61.44 MHz
    private static final IioRange DEFAULT_SAMPLE_RATE_RANGE = new IioRange(2_083_334, 1, 61_440_000);
    private static final float SAMPLE_SCALE = 1.0f / 2048.0f;
    //Bytes per complex sample in the buffer: 16-bit I and 16-bit Q
    private static final int SAMPLE_STEP_BYTES = 4;
    //Complex samples per buffer.  Large buffers keep the USB transfers efficient: 26 milliseconds at 5 MHz.
    private static final int BUFFER_SAMPLE_COUNT = 131_072;
    private static final int KERNEL_BUFFER_COUNT = 4;
    //Timeout for libiio operations, including waiting for a buffer of samples.  A buffer that doesn't arrive in this
    //time means that the device has stopped, such as when it's unplugged.
    private static final int CONTEXT_TIMEOUT_MILLISECONDS = 2000;
    private static final long STREAM_STOP_TIMEOUT_MILLISECONDS = 3000;
    private static final double USABLE_BANDWIDTH_PERCENT = 0.85;

    private final int mBus;
    private final String mPortAddress;
    private LibIio mLibIio;
    private IioContext mContext;
    private IioChannel mLocalOscillator;
    private IioChannel mReceiver;
    private IioDevice mReceiveDevice;
    private IioChannel mInphase;
    private IioChannel mQuadrature;
    private PlutoDeviceInformation mDeviceInfo;
    private List<PlutoSampleRate> mSampleRates = List.of();
    private PlutoSampleRate mSampleRate;
    private List<PlutoGainMode> mGainModes = List.of();
    private PlutoGainMode mGainMode;
    private int mGain = GAIN_DEFAULT;
    private long mMinimumTunableFrequency = MINIMUM_TUNABLE_FREQUENCY_HZ;
    private long mMaximumTunableFrequency = MAXIMUM_TUNABLE_FREQUENCY_HZ;
    private volatile float mSamplesPerMillisecond = 0.0f;
    private volatile boolean mStreaming;
    private IioBuffer mBuffer;
    private Thread mStreamThread;

    /**
     * Constructs an instance
     * @param bus usb
     * @param portAddress usb
     * @param tunerErrorListener to receive error notifications from this controller
     */
    public PlutoTunerController(int bus, String portAddress, ITunerErrorListener tunerErrorListener)
    {
        super(tunerErrorListener);
        mBus = bus;
        mPortAddress = portAddress;
        setMinimumFrequency(MINIMUM_TUNABLE_FREQUENCY_HZ);
        setMaximumFrequency(MAXIMUM_TUNABLE_FREQUENCY_HZ);
        setMiddleUnusableHalfBandwidth(0);
        setUsableBandwidthPercentage(USABLE_BANDWIDTH_PERCENT);
    }

    @Override
    public TunerType getTunerType()
    {
        return TunerType.PLUTOSDR;
    }

    @Override
    public int getBufferSampleCount()
    {
        return BUFFER_SAMPLE_COUNT;
    }

    @Override
    public void start() throws SourceException
    {
        getLock().lock();

        try
        {
            mLibIio = LibIio.get();
            String usbSerial = readUsbSerial();
            IioContextInfo info = findContext(usbSerial, mLibIio.scan("usb"));
            mContext = mLibIio.open(info.uri());
            mContext.setTimeout(CONTEXT_TIMEOUT_MILLISECONDS);

            IioDevice phy = mContext.device(PHY_DEVICE);
            mLocalOscillator = phy.channel(LO_CHANNEL, true);
            mReceiver = phy.channel(RX_CHANNEL, false);
            mReceiveDevice = mContext.device(RX_DEVICE);
            mInphase = mReceiveDevice.channel(I_CHANNEL, false);
            mQuadrature = mReceiveDevice.channel(Q_CHANNEL, false);

            String serial = firstNonBlank(mContext.attribute("hw_serial"), usbSerial, info.serial(), info.uri());
            mDeviceInfo = new PlutoDeviceInformation(serial,
                    firstNonBlank(mContext.attribute("hw_model"), "PlutoSDR"),
                    firstNonBlank(mContext.attribute(PHY_DEVICE + ",model"), "ad9363a"),
                    firstNonBlank(mContext.attribute("fw_version"), "unknown"),
                    info.uri(), mLibIio.version());

            IioRange frequencies = IioRange.parse(readOptional(mLocalOscillator, ATTRIBUTE_FREQUENCY_AVAILABLE),
                    DEFAULT_FREQUENCY_RANGE);
            mMinimumTunableFrequency = frequencies.minimum();
            mMaximumTunableFrequency = frequencies.maximum();
            setFrequencyExtents(mMinimumTunableFrequency, mMaximumTunableFrequency);

            IioRange rates = IioRange.parse(readOptional(mReceiver, ATTRIBUTE_SAMPLE_RATE_AVAILABLE),
                    DEFAULT_SAMPLE_RATE_RANGE);
            mSampleRates = PlutoSampleRate.getRates(rates.minimum(), rates.maximum());

            if(mSampleRates.isEmpty())
            {
                throw new SourceException("PlutoSDR sample rate range [" + rates.minimum() + " - " +
                        rates.maximum() + "] doesn't include any usable rates");
            }

            mGainModes = PlutoGainMode.parseAvailable(readOptional(mReceiver, ATTRIBUTE_GAIN_MODE_AVAILABLE));
            mSampleRate = null;
            mGainMode = null;

            setSampleRate(PlutoSampleRate.getClosest(mSampleRates, PlutoSampleRate.DEFAULT.getRate()));
            setFrequency(getDefaultFrequency(mMinimumTunableFrequency, mMaximumTunableFrequency));
            setGain(GAIN_DEFAULT);
            setGainMode(getDefaultGainMode(mGainModes));

            mLog.info("PlutoSDR [" + mDeviceInfo.model() + "] serial [" + mDeviceInfo.serial() + "] firmware [" +
                    mDeviceInfo.firmware() + "] started on [" + mDeviceInfo.uri() + "] - libiio " +
                    mDeviceInfo.library() + " - tunable range [" + mMinimumTunableFrequency + " - " +
                    mMaximumTunableFrequency + "] Hz");
        }
        catch(IioException | RuntimeException | LinkageError e)
        {
            closeContext();
            throw new SourceException("Can't start PlutoSDR tuner - " + e.getMessage(), e);
        }
        catch(SourceException se)
        {
            closeContext();
            throw se;
        }
        finally
        {
            getLock().unlock();
        }
    }

    @Override
    public void stop()
    {
        getLock().lock();

        try
        {
            stopStream();
            closeContext();
        }
        finally
        {
            getLock().unlock();
        }

        mNativeBufferBroadcaster.clear();
    }

    /**
     * Closes the libiio context and clears the references to its devices and channels.
     */
    private void closeContext()
    {
        IioContext context = mContext;
        mContext = null;
        mLocalOscillator = null;
        mReceiver = null;
        mReceiveDevice = null;
        mInphase = null;
        mQuadrature = null;

        if(context != null)
        {
            try
            {
                context.close();
            }
            catch(RuntimeException e)
            {
                mLog.error("Error closing PlutoSDR libiio context", e);
            }
        }
    }

    /**
     * Reads the USB serial number of the device at this controller's bus and port.  The device is closed again before
     * returning so that libiio can open it.
     * @return serial number, or null if it can't be read
     */
    private String readUsbSerial()
    {
        try(UsbContext usb = UsbDeviceLookup.createContext())
        {
            UsbDeviceInfo device = UsbDeviceLookup.find(usb, mBus, mPortAddress);

            if(device.serialNumberIndex() == 0)
            {
                return null;
            }

            try(UsbDeviceHandle handle = usb.open(device))
            {
                String serial = handle.readString(device.serialNumberIndex());
                return serial != null && !serial.isBlank() ? serial.trim() : null;
            }
            catch(UsbException e)
            {
                //Expected when the operating system driver doesn't let libusb open the device
                mLog.debug("Can't open PlutoSDR to read its USB serial number - " + LibUsb.errorName(e.code()));
            }
        }
        catch(SourceException e)
        {
            mLog.debug("Can't read PlutoSDR USB serial number - " + e.getMessage());
        }

        return null;
    }

    /**
     * Indicates if a libiio context description is for a PlutoSDR.
     */
    static boolean isPluto(IioContextInfo info)
    {
        if(!info.isUsb() || info.description() == null)
        {
            return false;
        }

        String description = info.description().toLowerCase(Locale.ROOT);
        return description.contains(String.format("%04x:%04x", USB_VENDOR_ID, USB_PRODUCT_ID)) ||
                description.contains("plutosdr") || description.contains("adalm-pluto");
    }

    /**
     * Finds the libiio context for the USB device.  The context is matched by serial number, or when the serial
     * number isn't available, by being the only PlutoSDR context.
     * @param serial of the USB device, or null when it can't be read
     * @param contexts from a libiio USB scan
     * @return matching context
     * @throws SourceException if there isn't exactly one match
     */
    static IioContextInfo findContext(String serial, List<IioContextInfo> contexts) throws SourceException
    {
        List<IioContextInfo> candidates = new ArrayList<>();

        for(IioContextInfo context : contexts)
        {
            if(isPluto(context))
            {
                if(serial != null && serial.equalsIgnoreCase(context.serial()))
                {
                    return context;
                }

                candidates.add(context);
            }
        }

        if(candidates.size() == 1 && (serial == null || candidates.getFirst().serial() == null))
        {
            return candidates.getFirst();
        }

        if(candidates.isEmpty())
        {
            throw new SourceException("libiio can't access the PlutoSDR - if using windows, install the PlutoSDR USB " +
                    "drivers from Analog Devices.  If using linux, check the PlutoSDR udev rules.");
        }

        if(serial == null)
        {
            throw new SourceException("Can't read the PlutoSDR USB serial number to choose between " +
                    candidates.size() + " PlutoSDR devices");
        }

        throw new SourceException("libiio can't access the PlutoSDR with serial number [" + serial +
                "] - it may be in use by another application");
    }

    /**
     * Default center frequency within the tunable range.
     */
    static long getDefaultFrequency(long minimum, long maximum)
    {
        return Math.clamp(FREQUENCY_DEFAULT, minimum, maximum);
    }

    /**
     * Default gain mode: slow attack AGC when the device supports it, otherwise the first mode.
     */
    static PlutoGainMode getDefaultGainMode(List<PlutoGainMode> modes)
    {
        return modes.contains(PlutoGainMode.DEFAULT) ? PlutoGainMode.DEFAULT : modes.getFirst();
    }

    /**
     * First value that isn't null or blank, or null.
     */
    private static String firstNonBlank(String... values)
    {
        for(String value : values)
        {
            if(value != null && !value.isBlank())
            {
                return value.trim();
            }
        }

        return null;
    }

    /**
     * Reads an attribute that the device might not have.
     * @return value, or null when it can't be read
     */
    private static String readOptional(IioChannel channel, String attribute)
    {
        try
        {
            return channel.read(attribute);
        }
        catch(IioException e)
        {
            mLog.debug("PlutoSDR doesn't report [" + channel.name() + "] attribute [" + attribute + "] - " +
                    e.getMessage());
            return null;
        }
    }

    @Override
    public void apply(TunerConfiguration tunerConfiguration) throws SourceException
    {
        if(!(tunerConfiguration instanceof PlutoTunerConfiguration config))
        {
            throw new IllegalArgumentException("Invalid tuner config:" + tunerConfiguration.getClass());
        }

        //Saved limits can be wider than this device, since Plutos report different tuning ranges.
        config.setMinimumFrequency(Math.max(config.getMinimumFrequency(), mMinimumTunableFrequency));
        config.setMaximumFrequency(Math.min(config.getMaximumFrequency() > 0 ? config.getMaximumFrequency() :
                mMaximumTunableFrequency, mMaximumTunableFrequency));

        if(config.getFrequency() < mMinimumTunableFrequency || config.getFrequency() > mMaximumTunableFrequency)
        {
            config.setFrequency(getDefaultFrequency(mMinimumTunableFrequency, mMaximumTunableFrequency));
        }

        PlutoSampleRate rate = PlutoSampleRate.getClosest(mSampleRates, config.getSampleRate());
        setSampleRate(rate);
        config.setSampleRate(rate.getRate());

        //Invoke super for frequency, frequency correction and autoPPM
        super.apply(config);

        int gain = Math.clamp(config.getGain(), GAIN_MINIMUM, GAIN_MAXIMUM);
        setGain(gain);
        config.setGain(gain);

        PlutoGainMode mode = mGainModes.contains(config.getGainMode()) ? config.getGainMode() :
                getDefaultGainMode(mGainModes);
        setGainMode(mode);
        config.setGainMode(mode);
    }

    @Override
    public long getTunedFrequency() throws SourceException
    {
        return mFrequencyController.getTunedFrequency();
    }

    @Override
    public void setTunedFrequency(long frequency) throws SourceException
    {
        getLock().lock();

        try
        {
            if(mLocalOscillator != null)
            {
                mLocalOscillator.writeLong(ATTRIBUTE_FREQUENCY, frequency);
            }
        }
        catch(IioException e)
        {
            throw new SourceException("Can't tune PlutoSDR to [" + frequency + "] - " + e.getMessage(), e);
        }
        finally
        {
            getLock().unlock();
        }
    }

    @Override
    public double getCurrentSampleRate()
    {
        return mSampleRate != null ? mSampleRate.getRate() : 0;
    }

    /**
     * Sample rates supported by the device.
     */
    public List<PlutoSampleRate> getSampleRates()
    {
        return mSampleRates;
    }

    /**
     * Current sample rate.
     */
    public PlutoSampleRate getPlutoSampleRate()
    {
        return mSampleRate;
    }

    /**
     * Sets the sample rate and the matching analog filter bandwidth.  The AD9363 changes its rate without restarting
     * the sample stream.
     * @param rate to set
     * @throws SourceException if the sample rate is locked or can't be set
     */
    public void setSampleRate(PlutoSampleRate rate) throws SourceException
    {
        getLock().lock();

        try
        {
            if(rate != mSampleRate && mReceiver != null)
            {
                if(isLockedSampleRate())
                {
                    throw new SourceException("Can't change PlutoSDR sample rate while channels are allocated");
                }

                try
                {
                    mReceiver.writeLong(ATTRIBUTE_SAMPLE_RATE, rate.getRate());
                    mReceiver.writeLong(ATTRIBUTE_BANDWIDTH, rate.getRate());
                }
                catch(IioException e)
                {
                    throw new SourceException("Can't set PlutoSDR sample rate to [" + rate + "] - " + e.getMessage(), e);
                }

                mSampleRate = rate;
                mSamplesPerMillisecond = rate.getRate() / 1000.0f;
                mFrequencyController.setSampleRate(rate.getRate());
            }
        }
        finally
        {
            getLock().unlock();
        }
    }

    /**
     * Gain control modes supported by the device.
     */
    public List<PlutoGainMode> getGainModes()
    {
        return mGainModes;
    }

    /**
     * Current gain control mode, or null before the tuner is started.
     */
    public PlutoGainMode getGainMode()
    {
        return mGainMode;
    }

    /**
     * Sets the gain control mode.  In manual mode, the manual gain is applied.
     * @param mode to set
     * @throws SourceException if the mode can't be set
     */
    public void setGainMode(PlutoGainMode mode) throws SourceException
    {
        getLock().lock();

        try
        {
            if(mReceiver != null)
            {
                mReceiver.write(ATTRIBUTE_GAIN_MODE, mode.getValue());
                mGainMode = mode;

                if(mode == PlutoGainMode.MANUAL)
                {
                    mReceiver.writeDouble(ATTRIBUTE_GAIN, mGain);
                }
            }
        }
        catch(IioException e)
        {
            throw new SourceException("Can't set PlutoSDR gain mode to [" + mode + "] - " + e.getMessage(), e);
        }
        finally
        {
            getLock().unlock();
        }
    }

    /**
     * Manual gain in dB.
     */
    public int getGain()
    {
        return mGain;
    }

    /**
     * Sets the manual gain, which is applied when the gain mode is manual.  The AGC modes set the gain themselves.
     * @param gain in dB, 0 to 71
     * @throws SourceException if the gain can't be set
     */
    public void setGain(int gain) throws SourceException
    {
        getLock().lock();

        try
        {
            mGain = gain;

            if(mReceiver != null && mGainMode == PlutoGainMode.MANUAL)
            {
                mReceiver.writeDouble(ATTRIBUTE_GAIN, gain);
            }
        }
        catch(IioException e)
        {
            throw new SourceException("Can't set PlutoSDR gain to [" + gain + "] - " + e.getMessage(), e);
        }
        finally
        {
            getLock().unlock();
        }
    }

    /**
     * Lowest frequency that the device can tune.
     */
    public long getMinimumTunableFrequency()
    {
        return mMinimumTunableFrequency;
    }

    /**
     * Highest frequency that the device can tune.
     */
    public long getMaximumTunableFrequency()
    {
        return mMaximumTunableFrequency;
    }

    /**
     * Device information, available once the tuner has been started.
     */
    public PlutoDeviceInformation getDeviceInfo()
    {
        return mDeviceInfo;
    }

    /**
     * Adds the IQ buffer listener and automatically starts streaming, if not already started.
     */
    @Override
    public void addBufferListener(Listener<INativeBuffer> listener)
    {
        getLock().lock();

        try
        {
            if(mContext != null)
            {
                super.addBufferListener(listener);

                if(!mStreaming)
                {
                    startStream();
                }
            }
        }
        catch(SourceException se)
        {
            mLog.error("Error starting streaming on PlutoSDR tuner", se);
        }
        finally
        {
            getLock().unlock();
        }
    }

    /**
     * Removes the IQ buffer listener and stops streaming if there are no more listeners.
     */
    @Override
    public void removeBufferListener(Listener<INativeBuffer> listener)
    {
        getLock().lock();

        try
        {
            super.removeBufferListener(listener);

            if(!hasBufferListeners())
            {
                stopStream();
            }
        }
        finally
        {
            getLock().unlock();
        }
    }

    /**
     * Enables the I and Q channels, creates the sample buffer and starts the stream thread.  Called with the lock held.
     */
    private void startStream() throws SourceException
    {
        IioBuffer buffer = null;

        try
        {
            mInphase.enable();
            mQuadrature.enable();

            try
            {
                mReceiveDevice.setKernelBuffersCount(KERNEL_BUFFER_COUNT);
            }
            catch(IioException e)
            {
                mLog.debug("Can't set PlutoSDR kernel buffer count - " + e.getMessage());
            }

            buffer = mReceiveDevice.createBuffer(BUFFER_SAMPLE_COUNT);
            long step = buffer.step();

            if(step != SAMPLE_STEP_BYTES)
            {
                throw new SourceException("PlutoSDR sample buffer has an unexpected format - [" + step +
                        "] bytes per sample instead of " + SAMPLE_STEP_BYTES);
            }
        }
        catch(IioException | RuntimeException | SourceException e)
        {
            if(buffer != null)
            {
                buffer.close();
            }

            disableChannels();

            if(e instanceof SourceException se)
            {
                throw se;
            }

            throw new SourceException("Can't start PlutoSDR sample stream - " + e.getMessage(), e);
        }

        IioBuffer streamBuffer = buffer;
        mBuffer = streamBuffer;
        mStreaming = true;
        mStreamThread = new Thread(() -> stream(streamBuffer), "sdrtrunk PlutoSDR " +
                (mDeviceInfo != null ? mDeviceInfo.serial() : ""));
        mStreamThread.setDaemon(true);
        mStreamThread.setPriority(Thread.MAX_PRIORITY);
        mStreamThread.start();
    }

    /**
     * Stops the stream thread and closes the sample buffer.  Called with the lock held.
     */
    private void stopStream()
    {
        Thread thread = mStreamThread;
        IioBuffer buffer = mBuffer;
        mStreaming = false;
        mStreamThread = null;
        mBuffer = null;

        if(buffer != null)
        {
            buffer.cancel();
        }

        if(thread != null && thread != Thread.currentThread())
        {
            try
            {
                thread.join(STREAM_STOP_TIMEOUT_MILLISECONDS);
            }
            catch(InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        }

        if(buffer != null)
        {
            if(thread == null || !thread.isAlive())
            {
                buffer.close();
            }
            else
            {
                //The buffer can't be destroyed while the thread might still be using it
                mLog.warn("PlutoSDR stream thread didn't stop - leaving its sample buffer open");
            }
        }

        disableChannels();
    }

    /**
     * Disables the I and Q channels, ignoring errors.
     */
    private void disableChannels()
    {
        try
        {
            if(mInphase != null)
            {
                mInphase.disable();
            }

            if(mQuadrature != null)
            {
                mQuadrature.disable();
            }
        }
        catch(RuntimeException e)
        {
            mLog.error("Error disabling PlutoSDR receive channels", e);
        }
    }

    /**
     * Receives samples on the stream thread and dispatches them to the buffer listeners until the stream is stopped or
     * fails.  A failure, such as when the device is unplugged, is reported as a tuner error.
     * @param buffer to refill
     */
    private void stream(IioBuffer buffer)
    {
        short[] samples = new short[BUFFER_SAMPLE_COUNT * 2];
        String failure = null;

        while(mStreaming)
        {
            try
            {
                int count = buffer.refill(samples);

                if(count > 0)
                {
                    broadcast(new FloatNativeBuffer(scale(samples, count), System.currentTimeMillis(),
                            mSamplesPerMillisecond));
                }
            }
            catch(IioException e)
            {
                if(mStreaming)
                {
                    failure = e.getMessage();
                }

                break;
            }
            catch(RuntimeException e)
            {
                mLog.error("Error dispatching PlutoSDR sample buffer", e);
            }
        }

        if(failure != null)
        {
            String message = "PlutoSDR sample stream stopped - " + failure;
            mLog.error(message);
            //Reported from another thread, since reporting the error stops the tuner, which waits for this thread
            ThreadPool.CACHED.execute(() -> setErrorMessage(message));
        }
    }

    /**
     * Scales 12-bit samples to the range -1 to 1.
     * @param samples interleaved complex samples
     * @param count of values to scale
     * @return scaled interleaved complex samples
     */
    static float[] scale(short[] samples, int count)
    {
        //Whole complex samples only
        int length = count - (count % 2);
        float[] scaled = new float[length];

        for(int x = 0; x < length; x++)
        {
            scaled[x] = samples[x] * SAMPLE_SCALE;
        }

        return scaled;
    }
}
