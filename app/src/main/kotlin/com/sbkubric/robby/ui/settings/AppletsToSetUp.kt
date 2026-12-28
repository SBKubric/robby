package com.sbkubric.robby.ui.settings

import com.sbkubric.robby.core.applet.Applet
import com.sbkubric.robby.core.applet.AppletCatalog

/** The cards of «Активные апплеты»: connectors first, otherwise in the order of the catalog. */
internal fun appletsToSetUp(catalog: AppletCatalog): List<Applet> =
    catalog.applets.filter { it.needsSetup }.sortedByDescending { it.isConnector }
