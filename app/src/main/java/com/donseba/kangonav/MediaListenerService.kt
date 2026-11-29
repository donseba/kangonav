package com.donseba.kangonav

import android.service.notification.NotificationListenerService

/**
 * Empty on purpose. Android only shares the list of active media sessions (what is playing,
 * play/pause state) with apps that have notification access, and that access is granted to a
 * notification listener service.
 */
class MediaListenerService : NotificationListenerService()
