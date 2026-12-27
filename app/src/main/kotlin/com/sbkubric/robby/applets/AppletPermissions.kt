package com.sbkubric.robby.applets

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.sbkubric.robby.core.applets.CallApplet
import com.sbkubric.robby.core.applets.SmsApplet
import com.sbkubric.robby.core.scenario.Scenario

/**
 * Android runtime permissions a trigger needs to receive its events, a condition to see the phone's state, or an action
 * to be performed. Element ids are unique across the catalog, so one map serves all of them, and each element has
 * permissions of its own: receiving SMS does not depend on the permission to send them.
 */
object AppletPermissions {

    /** The call state broadcast, the caller's number in it, and the caller's contact name. */
    private val callTrigger = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
    )

    private val byElement = mapOf(
        SmsApplet.INCOMING to listOf(Manifest.permission.RECEIVE_SMS),
        SmsApplet.SEND to listOf(Manifest.permission.SEND_SMS),
        CallApplet.INCOMING to callTrigger,
        CallApplet.MISSED to callTrigger,
        CallApplet.ACTIVE to listOf(Manifest.permission.READ_PHONE_STATE),
    )

    fun forElement(elementId: String): List<String> = byElement[elementId].orEmpty()

    /** What the scenarios that are switched on need, each permission once. */
    fun neededBy(scenarios: List<Scenario>): List<String> = scenarios.filter { it.enabled }
        .flatMap { listOf(it.trigger.id) + it.conditions.map { condition -> condition.id } + it.actions.map { action -> action.id } }
        .flatMap { forElement(it) }
        .distinct()

    fun missing(context: Context, elementId: String): List<String> =
        forElement(elementId).filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
}
