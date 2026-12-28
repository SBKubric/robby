package com.sbkubric.robby.core.applet

/**
 * How far an applet that needs setup is from working: «Не настроен», «Работает» or «Сломан» (something that only the
 * owner can put right, e.g. the service rejects the credentials).
 */
enum class SetupState { NOT_CONFIGURED, WORKING, BROKEN }
