package app.aipages;

import android.content.Intent;
import android.speech.RecognizerIntent;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class KitchenDictationTest {
    @Test @Config(sdk = 34)
    public void automaticModeLimitsSwitchingToRussianAndEnglish() {
        Intent intent = KitchenDictation.recognitionIntent("", "en-US");
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, false));
        assertEquals(RecognizerIntent.LANGUAGE_SWITCH_QUICK_RESPONSE, intent.getStringExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH));
        assertEquals(Arrays.asList("ru-RU", "en-US"),
                intent.getStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES));
    }

    @Test @Config(sdk = {28, 34})
    public void manualRussianOverridesEnglishDeviceLanguage() {
        Intent intent = KitchenDictation.recognitionIntent("ru-RU", "en-US");
        assertEquals("ru-RU", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE));
        assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH));
    }
}
