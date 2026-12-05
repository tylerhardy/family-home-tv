package com.gathin.tvhome;

import android.service.notification.NotificationListenerService;

/**
 * family: does nothing itself. Android hands the list of media sessions (what is playing, its title) only to an
 * app with an enabled notification listener, so this exists to be allowed once over ADB:
 * cmd notification allow_listener com.gathin.tvhome/com.gathin.tvhome.FamilyMediaListener
 * Notifications are never read. Without it the companion page shows the app in front but no title.
 */
public class FamilyMediaListener extends NotificationListenerService {
}
