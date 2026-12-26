package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.auth.AuthenticatedUser
import kotlin.uuid.Uuid

/** Whose orders the caller may see and cancel: null means everyone's, for those who manage orders. */
internal fun AuthenticatedUser.orderScope(): Uuid? = userId.takeUnless { "orders:manage" in permissions }
