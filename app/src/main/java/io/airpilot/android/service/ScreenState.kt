// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.service

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

// Continuing voice never authorizes inspecting or interacting with the lock screen.
fun screenUnavailable(c: Context): Boolean =
    c.getSystemService(PowerManager::class.java)?.isInteractive != true ||
        c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
