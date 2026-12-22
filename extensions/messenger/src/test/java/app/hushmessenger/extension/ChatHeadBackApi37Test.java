package app.hushmessenger.extension;

import org.junit.Before;
import org.robolectric.annotation.Config;

/**
 * The back swipe on an API 37 host. Messenger targets 37, where Android stops sending KEYCODE_BACK to apps that don't
 * opt out, so every case in ChatHeadBackTest runs again with Messenger's target.
 */
@Config(sdk = Api37Host.TARGET)
public class ChatHeadBackApi37Test extends ChatHeadBackTest {
    @Before public void onApi37Host() {
        Api37Host.target();
    }
}
