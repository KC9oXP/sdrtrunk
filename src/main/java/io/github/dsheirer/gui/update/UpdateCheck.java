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

package io.github.dsheirer.gui.update;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.dsheirer.properties.SystemProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.jar.Manifest;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.Label;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks the KC9oXP/sdrtrunk GitHub releases for a newer SDRTrunk + PlutoSDR build.
 *
 * Releases are tagged pluto-v[major].[minor].[patch] and the build's version (the jar's Implementation-Version) is
 * pluto-[major].[minor].[patch].  At startup, when enabled, the check runs once in the background and adds an
 * "Update available" menu to the menu bar when a newer release exists.  Help > Check for Updates runs it on demand and
 * always answers.  Nothing is downloaded or installed automatically: the user downloads the new zip and unzips it in
 * place of this one.  Settings are kept, since they live in the user's SDRTrunk folder.
 */
public class UpdateCheck
{
    private static final Logger mLog = LoggerFactory.getLogger(UpdateCheck.class);
    public static final String OWNER = "KC9oXP";
    public static final String REPOSITORY = "sdrtrunk";
    public static final String TAG_PREFIX = "pluto-v";
    static final String RELEASES_API = "https://api.github.com/repos/" + OWNER + "/" + REPOSITORY + "/releases?per_page=30";
    static final String RELEASES_PAGE = "https://github.com/" + OWNER + "/" + REPOSITORY + "/releases";
    private static final Pattern VERSION = Pattern.compile("(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})");
    private static final long START_DELAY_MILLISECONDS = 5000;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String PREFERENCE_AUTOMATIC = "automatic";
    private static final String PREFERENCE_SKIP_TAG = "skipTag";

    private final Supplier<Window> mOwner;
    private final MenuBar mMenuBar;
    private final Consumer<String> mBrowser;
    private final Preferences mPreferences = Preferences.userNodeForPackage(UpdateCheck.class);
    private final String mRunningVersion;
    private Menu mNotice;
    private volatile boolean mBusy;

    /**
     * Result of a check: the newest release, or an error.
     * @param tag of the newest release
     * @param version of the newest release
     * @param pageUrl of the release on GitHub
     * @param downloadUrl of the zip for this computer, or null
     * @param assetName of the zip, or null
     */
    record Newest(String tag, int[] version, String pageUrl, String downloadUrl, String assetName) {}

    /**
     * Constructs an instance
     * @param owner window for dialogs, which can be created after this check
     * @param menuBar that gets the update notice
     * @param browser opens a web page
     */
    public UpdateCheck(Supplier<Window> owner, MenuBar menuBar, Consumer<String> browser)
    {
        mOwner = owner;
        mMenuBar = menuBar;
        mBrowser = browser;
        mRunningVersion = readRunningVersion();
    }

    /**
     * Version of this build from the jar manifest, such as pluto-0.1.0, or null when it isn't a release build.
     */
    private static String readRunningVersion()
    {
        try
        {
            Manifest manifest = SystemProperties.getManifest(UpdateCheck.class);
            return manifest != null ? manifest.getMainAttributes().getValue("Implementation-Version") : null;
        }
        catch(Exception e)
        {
            return null;
        }
    }

    /**
     * Menu items for the Help menu: check now, and check at startup.
     */
    public List<MenuItem> createMenuItems()
    {
        MenuItem checkNow = new MenuItem("Check for Updates...");
        checkNow.setOnAction(event -> request(true));
        CheckMenuItem automatic = new CheckMenuItem("Check for Updates at Startup");
        automatic.setSelected(isAutomatic());
        automatic.selectedProperty().addListener((observable, oldValue, newValue) ->
            mPreferences.putBoolean(PREFERENCE_AUTOMATIC, newValue));
        return List.of(new SeparatorMenuItem(), checkNow, automatic);
    }

    /**
     * Indicates if the check runs at startup
     */
    public boolean isAutomatic()
    {
        return mPreferences.getBoolean(PREFERENCE_AUTOMATIC, true);
    }

    /**
     * Starts the background check at startup, when enabled and this is a release build.
     */
    public void startAutomatic()
    {
        if(!isAutomatic() || parse(mRunningVersion) == null)
        {
            return;
        }

        Thread thread = new Thread(() -> {
            try
            {
                Thread.sleep(START_DELAY_MILLISECONDS);
                request(false);
            }
            catch(InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        }, "sdrtrunk update check");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Asks GitHub for the releases.  Runs in the background and reports on the JavaFX thread.
     * @param manual true when the user asked, so that every outcome is shown
     */
    private void request(boolean manual)
    {
        if(mBusy)
        {
            return;
        }

        mBusy = true;
        HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(RELEASES_API)).timeout(TIMEOUT)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "sdrtrunk-pluto/" + (mRunningVersion != null ? mRunningVersion : "dev"))
            .GET().build();

        client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, throwable) -> {
            mBusy = false;
            Newest newest = null;
            String error = null;

            if(throwable != null)
            {
                error = throwable.getMessage();
            }
            else if(response.statusCode() != 200)
            {
                error = "GitHub answered with status " + response.statusCode();
            }
            else
            {
                try
                {
                    newest = findNewest(response.body(), isWindows());
                    if(newest == null)
                    {
                        error = "No releases were found.";
                    }
                }
                catch(RuntimeException e)
                {
                    error = "GitHub's answer could not be read.";
                }
            }

            final Newest result = newest;
            final String failure = error;
            Platform.runLater(() -> report(result, failure, manual));
        });
    }

    private static boolean isWindows()
    {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Finds the highest pluto-v release (drafts aren't public) in the GitHub releases JSON.
     * @param json from the releases API
     * @param windows true to look for the Windows zip
     * @return newest release, or null when there are none
     */
    static Newest findNewest(String json, boolean windows)
    {
        Newest best = null;
        JsonArray releases = JsonParser.parseString(json).getAsJsonArray();

        for(JsonElement element : releases)
        {
            JsonObject release = element.getAsJsonObject();

            if(release.has("draft") && release.get("draft").getAsBoolean())
            {
                continue;
            }

            String tag = string(release, "tag_name");

            if(tag == null || !tag.startsWith(TAG_PREFIX))
            {
                continue;
            }

            int[] version = parse(tag);

            if(version == null || (best != null && compare(version, best.version()) <= 0))
            {
                continue;
            }

            String download = null;
            String asset = null;

            if(release.has("assets") && release.get("assets").isJsonArray())
            {
                for(JsonElement assetElement : release.getAsJsonArray("assets"))
                {
                    JsonObject assetObject = assetElement.getAsJsonObject();
                    String name = string(assetObject, "name");

                    if(name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip") &&
                        (!windows || name.toLowerCase(Locale.ROOT).contains("windows")))
                    {
                        asset = name;
                        download = string(assetObject, "browser_download_url");
                        break;
                    }
                }
            }

            String page = string(release, "html_url");
            best = new Newest(tag, version, isTrusted(page) ? page : RELEASES_PAGE,
                isTrusted(download) ? download : null, isTrusted(download) ? asset : null);
        }

        return best;
    }

    private static String string(JsonObject object, String key)
    {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : null;
    }

    /**
     * Release pages and downloads are only ever opened on github.com in this repository, whatever the reply says.
     */
    static boolean isTrusted(String url)
    {
        if(url == null)
        {
            return false;
        }

        try
        {
            URI uri = URI.create(url);
            return "https".equals(uri.getScheme()) && "github.com".equals(uri.getHost()) && uri.getPath() != null &&
                uri.getPath().startsWith("/" + OWNER + "/" + REPOSITORY + "/");
        }
        catch(IllegalArgumentException e)
        {
            return false;
        }
    }

    /**
     * Parses the first major.minor.patch in a version or tag, such as pluto-0.1.0 or pluto-v0.1.0.
     * @return version numbers, or null when there isn't one
     */
    static int[] parse(String text)
    {
        if(text == null)
        {
            return null;
        }

        Matcher matcher = VERSION.matcher(text);

        if(!matcher.find())
        {
            return null;
        }

        return new int[]{Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
            Integer.parseInt(matcher.group(3))};
    }

    /**
     * Compares two versions.
     * @return negative, zero or positive as a is lower than, equal to or higher than b
     */
    static int compare(int[] a, int[] b)
    {
        for(int x = 0; x < 3; x++)
        {
            int difference = Integer.compare(a[x], b[x]);

            if(difference != 0)
            {
                return difference;
            }
        }

        return 0;
    }

    static String toString(int[] version)
    {
        return version[0] + "." + version[1] + "." + version[2];
    }

    /**
     * Reports the result on the JavaFX thread.
     */
    private void report(Newest newest, String error, boolean manual)
    {
        String running = mRunningVersion != null ? mRunningVersion : "a development build";

        if(error != null)
        {
            mLog.info("Update check failed: " + error);

            if(manual)
            {
                show(Alert.AlertType.WARNING, "The update check didn't work:\n\n" + error +
                    "\n\nReleases are listed at " + RELEASES_PAGE);
            }

            return;
        }

        int[] runningVersion = parse(mRunningVersion);
        boolean newer = runningVersion == null || compare(newest.version(), runningVersion) > 0;

        if(!newer)
        {
            mLog.info("Update check: this is the newest version (" + running + ", newest release " + newest.tag() + ")");
            hideNotice();

            if(manual)
            {
                show(Alert.AlertType.INFORMATION, "You have the newest version.\n\nRunning: " + running +
                    "\nNewest release: " + newest.tag());
            }

            return;
        }

        String version = toString(newest.version());
        mLog.info("Update check: version " + version + " is available (" + newest.pageUrl() + "), running " + running);

        if(manual)
        {
            askAbout(newest, running);
        }
        else if(!newest.tag().equals(mPreferences.get(PREFERENCE_SKIP_TAG, "")))
        {
            showNotice(newest, running);
        }
    }

    /**
     * Shows the update dialog with Download, Open the release page, Skip this version and Later.
     */
    private void askAbout(Newest newest, String running)
    {
        ButtonType download = new ButtonType("Download", ButtonBar.ButtonData.OK_DONE);
        ButtonType page = new ButtonType("Open the Release Page", ButtonBar.ButtonData.OTHER);
        ButtonType skip = new ButtonType("Skip This Version", ButtonBar.ButtonData.LEFT);
        ButtonType later = new ButtonType("Later", ButtonBar.ButtonData.CANCEL_CLOSE);

        String text = "Version " + toString(newest.version()) + " is available (you have " + running + ").\n\n" +
            "Nothing is installed automatically: unzip the new version and run it in place of this one.  Your " +
            "settings, playlists and recordings are kept.";

        Alert alert = new Alert(Alert.AlertType.INFORMATION, text);
        alert.setTitle("Check for Updates");
        alert.setHeaderText("SDRTrunk + PlutoSDR " + toString(newest.version()));
        alert.getButtonTypes().setAll(newest.downloadUrl() != null ? List.of(download, page, skip, later) :
            List.of(page, skip, later));
        if(mOwner.get() != null)
        {
            alert.initOwner(mOwner.get());
        }
        alert.showAndWait().ifPresent(choice -> {
            if(choice == download)
            {
                mBrowser.accept(newest.downloadUrl());
            }
            else if(choice == page)
            {
                mBrowser.accept(newest.pageUrl());
            }
            else if(choice == skip)
            {
                mPreferences.put(PREFERENCE_SKIP_TAG, newest.tag());
                hideNotice();
                return;
            }

            showNotice(newest, running);
        });
    }

    /**
     * Adds (or updates) the amber "Update available" menu at the end of the menu bar.
     */
    private void showNotice(Newest newest, String running)
    {
        hideNotice();
        Label badge = new Label("⬆ Update: " + toString(newest.version()) + " available");
        badge.setStyle("-fx-background-color: #d08a00; -fx-text-fill: white; -fx-font-weight: bold; " +
            "-fx-padding: 0 6 0 6; -fx-background-radius: 3;");
        mNotice = new Menu("", badge);

        List<MenuItem> items = new ArrayList<>();
        MenuItem details = new MenuItem("What's New...");
        details.setOnAction(event -> askAbout(newest, running));
        items.add(details);

        if(newest.downloadUrl() != null)
        {
            MenuItem download = new MenuItem("Download " + newest.assetName());
            download.setOnAction(event -> mBrowser.accept(newest.downloadUrl()));
            items.add(download);
        }

        MenuItem page = new MenuItem("Open the Release Page");
        page.setOnAction(event -> mBrowser.accept(newest.pageUrl()));
        items.add(page);
        items.add(new SeparatorMenuItem());
        MenuItem skip = new MenuItem("Skip This Version");
        skip.setOnAction(event -> {
            mPreferences.put(PREFERENCE_SKIP_TAG, newest.tag());
            hideNotice();
        });
        items.add(skip);
        mNotice.getItems().setAll(items);
        mMenuBar.getMenus().add(mNotice);
    }

    private void hideNotice()
    {
        if(mNotice != null)
        {
            mMenuBar.getMenus().remove(mNotice);
            mNotice = null;
        }
    }

    private void show(Alert.AlertType type, String text)
    {
        Alert alert = new Alert(type, text);
        alert.setTitle("Check for Updates");
        alert.setHeaderText(null);
        if(mOwner.get() != null)
        {
            alert.initOwner(mOwner.get());
        }
        alert.show();
    }
}
