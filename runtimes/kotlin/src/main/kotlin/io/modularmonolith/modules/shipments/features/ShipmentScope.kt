package io.modularmonolith.modules.shipments.features

import io.modularmonolith.common.auth.AuthenticatedUser
import kotlin.uuid.Uuid

/** Whose shipments the caller may see: null means everyone's, for those who manage shipments. */
internal fun AuthenticatedUser.shipmentScope(): Uuid? = userId.takeUnless { "shipments:manage" in permissions }
