/*
 * Copyright (C) 2014 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// TODO: Remove VoltAir references in this file.
package ai.elimu.voltair;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager.NameNotFoundException;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.Toast;

import ai.elimu.voltair.R;
import org.literacyapp.utils.SoundManager;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.qtproject.qt5.android.bindings.QtActivity;

import android.preference.PreferenceManager;
import android.content.SharedPreferences;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;


/**
 * @brief Subclass of QtActivity to provide Android-specific functionality.
 *
 * This class is responsible for:
 *   - Managing the activity lifecyle events
 *   - Capturing @c InputEvent%s
 *   - Notifying the native C++ application of relevant events
 *   - Providing hooks for Google Play Games Services (GPGS) sign-in, achievements, and cloud sync
 *   - Providing hooks for Google Analytics (GA)
 *   - Exposing Android-specific SoundManager APIs to native code for gapless playback of background
 *     music (BGM)
 */
public class VoltAirActivity extends QtActivity implements InputManager.InputDeviceListener {
    private static final String LOG_TAG = VoltAirActivity.class.getName();
    private static final String VOLTAIR_PREFS = "VoltAirPreferences";
    public static final String PREF_STUDENT_LETTERS = "pref_student_letters";
    // Request code when invoking Activities whose result we don't care about.
    private static final int RC_UNUSED = 5001;
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    // elimu.ai Content Provider (https://github.com/elimu-ai/content-provider)
    private static final String CONTENT_PROVIDER_APPLICATION_ID = "ai.elimu.content_provider";
    private static final int NUMBER_OF_LETTERS = 2;
    // IPA value of the sound of a silent letter-sound
    private static final String SILENT_SOUND_IPA = "\u2205";

    // elimu.ai Analytics (https://github.com/elimu-ai/analytics)
    private static final String ANALYTICS_APPLICATION_ID = "ai.elimu.analytics";
    private static final String ACTION_LITERACY_LEARNING_EVENT =
            "ai.elimu.intent.action.LITERACY_LEARNING_EVENT";
    // Value from ai.elimu.model.v2.enums.analytics.ContentType.
    private static final String CONTENT_TYPE_LETTER_SOUND = "LETTER_SOUND";
    // Keys from ai.elimu.analytics.utils.BundleKeys. Do not change these values.
    private static final String KEY_PACKAGE_NAME = "package_name";
    private static final String KEY_ADDITIONAL_DATA = "additional_data";
    private static final String KEY_LITERACY_SKILL = "literacy_skill";
    private static final String KEY_LETTER_SOUND_LETTERS = "letter_sound_letters";
    private static final String KEY_LETTER_SOUND_SOUNDS = "letter_sound_sounds";
    private static final String KEY_LETTER_SOUND_ID = "letter_sound_id";
    // Value from ai.elimu.model.v2.enums.content.LiteracySkill.
    private static final String LITERACY_SKILL_LETTER_IDENTIFICATION = "LETTER_IDENTIFICATION";

    private AudioManager mAudioManager = null;
    private InputManager mInputManager = null;
    private boolean mSignInFailed = false;
    private boolean mSyncing = false;
    // Data to save to cloud when connection is established
    private String mBufferedCloudData = null;
    private SoundManager mSoundManager = null;
    private StudentUpdateReceiver mStudentUpdateReceiver = null;
    private TextToSpeech mTextToSpeech = null;
    private volatile boolean mTextToSpeechReady = false;
    private String mLanguageDir = null;
    // The letter-sound ID of each letter loaded from the Content Provider
    private final Map<String, Long> mLetterSoundIds = new ConcurrentHashMap<>();

    /**
     * @brief Called when the activity is starting.
     *
     * Initializes services for BGM, GPGS, and GA.
     * @param savedInstanceState Bundle that contains the data that was most recently supplied by
     * the activity through @c onSaveInstanceState()
     */
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mAudioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        mInputManager = (InputManager) getSystemService(INPUT_SERVICE);

        mSoundManager = new SoundManager();

        mTextToSpeech = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS || mTextToSpeech == null) {
                    Log.w(LOG_TAG, "TextToSpeech not available");
                    return;
                }
                // Same language as the letter images
                int result = mTextToSpeech.setLanguage(new Locale(getLanguageDir()));
                mTextToSpeechReady = result >= TextToSpeech.LANG_AVAILABLE;
                if (!mTextToSpeechReady) {
                    Log.w(LOG_TAG, "TextToSpeech language not available: " + getLanguageDir());
                }
            }
        });

        mStudentUpdateReceiver = new StudentUpdateReceiver();
        mStudentUpdateReceiver.setActivity(this);
        IntentFilter filter = new IntentFilter();
        filter.addAction("literacyapp.intent.action.STUDENT_UPDATED");
        registerReceiver(mStudentUpdateReceiver, filter);
        onApplicationCreate();
    }

    /**
     * @brief Called after onCreate() or @c onRestart() when the activity is being displayed to the
     * user.
     * @note This may automatically kick off a GPGS sign-in flow. See
     * GooglePlayServicesHelper#onStart for more information.
     */
    @Override
    public void onStart() {
        super.onStart();

        mInputManager.registerInputDeviceListener(this, null);

        // Restore preferences.
        SharedPreferences settings = getSharedPreferences(VOLTAIR_PREFS, Context.MODE_PRIVATE);

        mSoundManager.onStart(this);

        onApplicationStart();
    }

    /**
     * @brief Called when the activity has returned to the foreground (although not necessarily
     * having window focus) and is ready for user interaction.
     */
    @Override
    public void onResume() {
        super.onResume();
        onApplicationResume();
    }

    /**
     * @brief Called when the activity is going into the background, but has not yet been killed.
     */
    @Override
    public void onPause() {
        super.onPause();
        onApplicationPause();
    }

    /**
     * @brief Called when the activity is no longer visible to the user.
     */
    @Override
    public void onStop() {
        super.onStop();

        mInputManager.unregisterInputDeviceListener(this);

        // Save preferences.
        saveBufferedAchievements();

        mSoundManager.onStop();

        onApplicationStop();
    }

    /**
     * @brief Called when the activity is finishing or being killed by the system.
     */
    @Override
    public void onDestroy() {
        if (mStudentUpdateReceiver != null) {
            unregisterReceiver(mStudentUpdateReceiver);
            mStudentUpdateReceiver = null;
        }
        if (mTextToSpeech != null) {
            mTextToSpeech.shutdown();
            mTextToSpeech = null;
            mTextToSpeechReady = false;
        }
        super.onDestroy();
        onApplicationDestroy();
    }

    /**
     * @brief Called to process (and possibly intercept) generic motion events.
     * @param event Generic @c MotionEvent to handle
     * @returns @c true if @p event was handled
     */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (isGamepadEvent(event)) {
            if (onGamepadMotionEvent(event)) {
                return true;
            }
        } else if (isTouchNavigationEvent(event)) {
            if (onTouchNavigationMotionEvent(event)) {
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    /**
     * @brief Called to process (and possibly intercept) key events.
     * @param event @c KeyEvent to handle
     * @returns @c true if @p event was handled
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            // Since QtActivity does not handle volume (throwing the events on the floor) and we
            // cannot call super.super, we must handle managing of the volume here
            // TODO: Figure out how to get the volume Ui slide to show up without permanently
            // breaking immersive mode.
            switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                mAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE, 0 /* No flags */);
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                mAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER, 0 /* No flags */);
                break;
            }
        }

        // QtActivity (i.e. super) will convert all key events to QKeyEvents and *always* return
        // true saying it accepted the event -- even on Gamepad key events it doesn't understand.
        // This is annoying, and unfortunately means that we must always let controllers take a look
        // at the event even if QtActivity understood it and accepted it for use (e.g. in the UI).
        // However, we must be careful with events that are successfully translated (e.g. Keyboard
        // key events) so as to not spawn two separate controllers (one here with the Android
        // KeyEvent, and the other one in "InputArea" with the translated QKeyEvent).
        if (isGamepadEvent(event)) {
            if (onGamepadKeyEvent(event)) {
                return true;
            }
        } else if (isTouchNavigationEvent(event)) {
            if (onTouchNavigationKeyEvent(event)) {
                return true;
            }
        } else if (isKeyboardEvent(event)) {
            if (onKeyboardKeyEvent(event)) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /**
     * @brief Called whenever an input device has been added to the system.
     * @param deviceId Id of the input device that was added
     */
    @Override
    public void onInputDeviceAdded(int deviceId) {
        // Do nothing. We only care about when a device disconnects as we lazily initialize.
    }

    /**
     * @brief Called whenever the properties of an input device have changed since they were last
     * queried.
     * @param deviceId Id of the input device that has changed
     */
    @Override
    public void onInputDeviceChanged(int deviceId) {
        // Do nothing. We only care about when a device disconnects as we lazily initialize.
    }

    /**
     * @brief Called whenever an input device has been removed from the system.
     * @param deviceId Id of the input device that was removed
     */
    @Override
    public void onInputDeviceRemoved(int deviceId) {
        onControllerDisconnect(deviceId);
    }

    /**
     * @brief Returns the hardware deviceId of the touch screen input device, or -1 if none exists.
     * @note If multiple touch screen devices are present, this returns the id of the first one
     * discovered.
     */
    public int getTouchScreenDeviceId() {
        for (int deviceId : mInputManager.getInputDeviceIds()) {
            InputDevice device = mInputManager.getInputDevice(deviceId);
            if (isSourceType(device, InputDevice.SOURCE_TOUCHSCREEN)) {
                return device.getId();
            }
        }
        return -1;
    }

    /**
     * @brief Returns a reference to the Java-based SoundManager used for achieving gapless BGM
     * playback.
     */
    public SoundManager getSoundManager() {
        return mSoundManager;
    }

    /**
     * @brief Returns the version string of the Android application.
     */
    public String getVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0 /*no flags*/).versionName;
        } catch (NameNotFoundException e) {
            Log.e(LOG_TAG, e.getMessage());
            return null;
        }
    }

    /**
     * @brief Native callback for onCreate() lifecycle event.
     */
    public native void onApplicationCreate();
    /**
     * @brief Native callback for onStart() lifecycle event.
     */
    public native void onApplicationStart();
    /**
     * @brief Native callback for onResume() lifecycle event.
     */
    public native void onApplicationResume();
    /**
     * @brief Native callback for onPause() lifecycle event.
     */
    public native void onApplicationPause();
    /**
     * @brief Native callback for onStop() lifecycle event.
     */
    public native void onApplicationStop();
    /**
     * @brief Native callback for onDestroy() lifecycle event.
     */
    public native void onApplicationDestroy();
    /**
     * @brief Native callback for onInputDeviceRemoved().
     */
    public native void onControllerDisconnect(int deviceId);
    /**
     * @brief Native callback for dispatchGenericMotionEvent() of gamepad related @c MotionEvent%s.
     */
    public native boolean onGamepadMotionEvent(MotionEvent e);
    /**
     * @brief Native callback for dispatchGenericMotionEvent() of touch navigation related @c
     * MotionEvent%s.
     */
    public native boolean onTouchNavigationMotionEvent(MotionEvent e);
    /**
     * @brief Native callback for dispatchKeyEvent() of gamepad related @c KeyEvent%s.
     */
    public native boolean onGamepadKeyEvent(KeyEvent e);
    /**
     * @brief Native callback for dispatchKeyEvent() of touch navigation related @c KeyEvent%s.
     */
    public native boolean onTouchNavigationKeyEvent(KeyEvent e);
    /**
     * @brief Native callback for dispatchKeyEvent() of keyboard related @c KeyEvent%s.
     */
    public native boolean onKeyboardKeyEvent(KeyEvent e);
    /**
     * @brief Native callback for onSignInSucceeded() and onSignInFailed().
     * @param signedIntoCloud @c true if notifying of sign-in success
     */
    public native void onSignedIntoCloudChanged(boolean signedIntoCloud);
    /**
     * @brief Native callback for onStateLoaded().
     * @param statusCode Status code indicating load result and possible errors
     * @param data String encoded loaded save game data or null if loading error occurred
     */
    public native void onCloudDataLoaded(int statusCode, String data);
    /**
     * @brief Native callback for onStateConflict().
     * @param localData String encoded local save game data that is in conflict
     * @param serverData String encoded cloud save game data that is in conflict
     */
    public native String onCloudDataConflict(String localData, String serverData);

    public native void onStudentUpdateReceiver(String availableLetters);

    private static boolean isSourceType(InputDevice device, int querySource) {
        if (device == null) {
            return false;
        } else {
            return (device.getSources() & querySource) == querySource;
        }
    }
    private static boolean isFromSource(InputEvent event, int querySource) {
        return isSourceType(event.getDevice(), querySource);
    }
    private static boolean isTouchNavigationEvent(InputEvent event) {
        return isFromSource(event, InputDevice.SOURCE_TOUCH_NAVIGATION)
                && isFromSource(event, InputDevice.SOURCE_KEYBOARD);
    }
    private static boolean isGamepadEvent(MotionEvent event) {
        return (isFromSource(event, InputDevice.SOURCE_JOYSTICK)
                || isFromSource(event, InputDevice.SOURCE_GAMEPAD))
               && event.getActionMasked() == MotionEvent.ACTION_MOVE;
    }
    private static boolean isGamepadEvent(KeyEvent event) {
        return isFromSource(event, InputDevice.SOURCE_JOYSTICK)
                || isFromSource(event, InputDevice.SOURCE_GAMEPAD);
    }
    private static boolean isKeyboardEvent(KeyEvent event) {
        return isFromSource(event, InputDevice.SOURCE_KEYBOARD);
    }

    private String getAchievementId(String name) {
        int id = getResources().getIdentifier(name, "string", getPackageName());
        return getString(id);
    }

    private String getAchievementTitle(String name) {
        int id = getResources().getIdentifier(String.format("%s_title", name), "string",
                getPackageName());
        return getString(id);
    }

    // TODO: Move this into C++ and use the styled custom toast.
    private void showAchievementToast(final String prefix, final String achievementName) {
        runOnUiThread(new Runnable() {
            public void run() {
                Toast toast = Toast.makeText(VoltAirActivity.this, String.format("%s: %s",
                        prefix, getAchievementTitle(achievementName)), Toast.LENGTH_LONG);
                toast.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 0);
                toast.show();
            }});
    }

    private void saveBufferedAchievements() {
    }

    public void studentUpdateReceiver(String availableLetters) {
        if (availableLetters != null) {
            Log.i(LOG_TAG, availableLetters);
        }

        SharedPreferences settings = getSharedPreferences(VOLTAIR_PREFS, Context.MODE_PRIVATE);
        settings.edit().putString(PREF_STUDENT_LETTERS, availableLetters).commit();

        onStudentUpdateReceiver(availableLetters);
    }

    public String getValidLetters() {
        String letters = "et"; // English
        if ("sw".equals(getLanguageDir())) {
            letters = "ai";
        }
        if ("hi".equals(getLanguageDir())) {
            letters = "\u0915\u0939"; // Hindi: क ह
        }
        letters = getLettersToMemorize(letters);
        SharedPreferences settings = getSharedPreferences(VOLTAIR_PREFS, Context.MODE_PRIVATE);
        if (settings != null) {
            letters = settings.getString(PREF_STUDENT_LETTERS, letters);
        }
        return letters;
    }

    /**
     * @brief Loads the letters of the most frequent letter-sounds that the student has not yet
     * memorized. If fewer than NUMBER_OF_LETTERS are left, the most frequent memorized ones
     * are added.
     * @param defaultLetters Returned if the letters cannot be loaded
     */
    private String getLettersToMemorize(String defaultLetters) {
        // The Content Provider returns the letter-sounds ordered by usage count, most frequent
        // first
        Uri uri = Uri.parse("content://" + CONTENT_PROVIDER_APPLICATION_ID
                + ".provider.letter_sound_provider/letter_sounds");
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor == null) {
                Log.w(LOG_TAG, "Content Provider not available");
                return defaultLetters;
            }
            mLetterSoundIds.clear();
            StringBuilder letters = new StringBuilder();
            StringBuilder memorizedLetters = new StringBuilder();
            while (letters.length() < NUMBER_OF_LETTERS && cursor.moveToNext()) {
                long letterSoundId = cursor.getLong(cursor.getColumnIndexOrThrow("id"));
                if (!hasSound(letterSoundId)) {
                    continue;
                }
                String letter = getLetter(letterSoundId);
                // The game shows one character at a time. Several letter-sounds can share a letter.
                if (letter == null || letter.length() != 1 || letters.indexOf(letter) >= 0) {
                    continue;
                }
                if (getRecallProbability(letterSoundId)
                        < SpacedRepetitionHelper.MASTERY_THRESHOLD) {
                    letters.append(letter);
                    mLetterSoundIds.put(letter, letterSoundId);
                } else {
                    memorizedLetters.append(letter);
                    // Do not replace the ID of a more frequent letter-sound with the same letter
                    mLetterSoundIds.putIfAbsent(letter, letterSoundId);
                }
            }
            for (int i = 0; i < memorizedLetters.length()
                    && letters.length() < NUMBER_OF_LETTERS; i++) {
                String letter = memorizedLetters.substring(i, i + 1);
                if (letters.indexOf(letter) < 0) {
                    letters.append(letter);
                }
            }
            return letters.length() == NUMBER_OF_LETTERS ? letters.toString() : defaultLetters;
        } catch (Exception e) {
            Log.e(LOG_TAG, "Error loading letter-sounds from the Content Provider", e);
            return defaultLetters;
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * @brief Checks the sounds of a letter-sound in the elimu.ai Content Provider app.
     * @return @c false if none of the sounds has an IPA value other than "\u2205" (silent)
     */
    private boolean hasSound(long letterSoundId) {
        Uri uri = Uri.parse("content://" + CONTENT_PROVIDER_APPLICATION_ID
                + ".provider.sound_provider/sounds/by-letter-sound-id/" + letterSoundId);
        Cursor cursor = getContentResolver().query(uri, null, null, null, null);
        if (cursor == null) {
            return false;
        }
        try {
            while (cursor.moveToNext()) {
                String valueIpa = cursor.getString(cursor.getColumnIndexOrThrow("valueIpa"));
                if (!SILENT_SOUND_IPA.equals(valueIpa)) {
                    return true;
                }
            }
            return false;
        } finally {
            cursor.close();
        }
    }

    /**
     * @brief Loads the letter of a letter-sound from the elimu.ai Content Provider app.
     * @return The first letter, or @c null if the letter-sound has no letters or more than 2
     */
    private String getLetter(long letterSoundId) {
        Uri uri = Uri.parse("content://" + CONTENT_PROVIDER_APPLICATION_ID
                + ".provider.letter_provider/letters/by-letter-sound-id/" + letterSoundId);
        Cursor cursor = getContentResolver().query(uri, null, null, null, null);
        if (cursor == null) {
            return null;
        }
        try {
            if (cursor.getCount() > 2 || !cursor.moveToFirst()) {
                return null;
            }
            // A second letter is a virama or nukta, so the first one is the base letter
            return cursor.getString(cursor.getColumnIndexOrThrow("text"));
        } finally {
            cursor.close();
        }
    }

    /**
     * @brief Calculates the probability that the student can recall a letter-sound, based on the
     * assessment events stored in the elimu.ai Analytics app.
     * @return 0 if there are no events, or if they cannot be loaded
     */
    private float getRecallProbability(long letterSoundId) {
        Uri uri = Uri.parse("content://" + ANALYTICS_APPLICATION_ID
                + ".provider.literacy_assessment_event_provider/events/"
                + LITERACY_SKILL_LETTER_IDENTIFICATION + "/" + letterSoundId + "/"
                + CONTENT_TYPE_LETTER_SOUND);
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor == null) {
                return 0.0f;
            }
            // The events are ordered by timestamp, most recent first
            int numberOfCorrectInSequence = 0;
            long mostRecentTimestamp = 0;
            while (cursor.moveToNext()
                    && cursor.getFloat(cursor.getColumnIndexOrThrow("masteryScore")) == 1.0f) {
                if (numberOfCorrectInSequence == 0) {
                    mostRecentTimestamp =
                            cursor.getLong(cursor.getColumnIndexOrThrow("timestamp"));
                }
                numberOfCorrectInSequence++;
            }
            return SpacedRepetitionHelper.getRecallProbability(numberOfCorrectInSequence,
                    System.currentTimeMillis() - mostRecentTimestamp);
        } catch (Exception e) {
            Log.e(LOG_TAG, "Error loading assessment events from Analytics", e);
            return 0.0f;
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * @brief Gets the language folder of the letter images, based on the language of the
     * educational content. Falls back to the device language if the Content Provider has none,
     * and to English if there are no letter images for the content language.
     * @return A language folder, e.g. "hi"
     */
    public synchronized String getLanguageDir() {
        if (mLanguageDir != null) {
            return mLanguageDir;
        }
        String contentLanguage = getContentLanguage();
        if (contentLanguage != null) {
            String languageDir = toLanguageDir(contentLanguage);
            mLanguageDir = hasLetterImages(languageDir) ? languageDir : "en";
            return mLanguageDir;
        }
        String language = Locale.getDefault().getLanguage();
        return "sw".equals(language) || "hi".equals(language) ? language : "en";
    }

    // The cases are the names in ai.elimu.model.v2.enums.Language
    private static String toLanguageDir(String contentLanguage) {
        switch (contentLanguage) {
            case "ENG":
                return "en";
            case "HIN":
                return "hi";
            case "TGL":
                return "tl";
            case "THA":
                return "th";
            case "VIE":
                return "vi";
            default:
                Log.w(LOG_TAG, "Unknown content language: " + contentLanguage);
                return "en";
        }
    }

    private boolean hasLetterImages(String languageDir) {
        try {
            String[] fileNames = getAssets().list("assets/images/letters/" + languageDir);
            return fileNames != null && fileNames.length > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * @brief Loads the language of the educational content from the elimu.ai Content Provider app.
     * @return A name from ai.elimu.model.v2.enums.Language, e.g. "HIN", or @c null if it cannot
     * be loaded
     */
    private String getContentLanguage() {
        Uri uri = Uri.parse("content://" + CONTENT_PROVIDER_APPLICATION_ID
                + ".provider.language_provider/language");
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor == null || !cursor.moveToFirst()) {
                Log.w(LOG_TAG, "Language not available from the Content Provider");
                return null;
            }
            return cursor.getString(cursor.getColumnIndexOrThrow("language"));
        } catch (Exception e) {
            Log.e(LOG_TAG, "Error loading the language from the Content Provider", e);
            return null;
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * @brief Speaks a letter using Android's text-to-speech engine.
     * @param letter The letter that the student collected, e.g. "\u0915"
     */
    public void playLetterSound(String letter) {
        if (mTextToSpeechReady) {
            mTextToSpeech.speak(letter, TextToSpeech.QUEUE_FLUSH, null, "letter");
        }
    }

    /**
     * @brief Reports a literacy learning event to the elimu.ai Analytics app, by sending a
     * broadcast Intent.
     *
     * The action and extra keys must match the ones used by the elimu.ai Analytics app (see
     * {@code ai.elimu.analytics.utils.LearningEventUtil} and {@code BundleKeys} in
     * https://github.com/elimu-ai/analytics).
     * @param letter The letter that the student collected, e.g. "e"
     */
    public void reportLiteracyLearningEvent(String letter) {
        Log.i(LOG_TAG, "reportLiteracyLearningEvent: " + letter);
        try {
            // TODO: Replace hardcoded sounds with data from the elimu.ai Content Provider.
            String soundIpa = null;
            if ("e".equals(letter)) {
                soundIpa = "e";
            } else if ("t".equals(letter)) {
                soundIpa = "t";
            } else if ("a".equals(letter)) {
                soundIpa = "a";
            }

            Intent intent = new Intent();
            intent.setPackage(ANALYTICS_APPLICATION_ID);
            intent.setAction(ACTION_LITERACY_LEARNING_EVENT);
            intent.putExtra(KEY_PACKAGE_NAME, getPackageName());
            intent.putExtra(KEY_LITERACY_SKILL, LITERACY_SKILL_LETTER_IDENTIFICATION);

            JSONObject additionalData = new JSONObject();
            additionalData.put("is_letter_collected", true);
            additionalData.put(KEY_LETTER_SOUND_LETTERS, new JSONArray().put(letter));

            JSONArray sounds = new JSONArray();
            if (soundIpa != null) {
                sounds.put(soundIpa);
            }
            additionalData.put(KEY_LETTER_SOUND_SOUNDS, sounds);
            // Unknown for default letters that were not loaded from the Content Provider
            Long letterSoundId = mLetterSoundIds.get(letter);
            if (letterSoundId != null) {
                additionalData.put(KEY_LETTER_SOUND_ID, letterSoundId.longValue());
            }
            intent.putExtra(KEY_ADDITIONAL_DATA, additionalData.toString());

            sendBroadcast(intent);
        } catch (Exception e) {
            Log.e(LOG_TAG, "Error during Intent preparation", e);
        }
    }

}
