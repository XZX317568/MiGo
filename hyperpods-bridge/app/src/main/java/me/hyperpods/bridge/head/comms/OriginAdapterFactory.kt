package me.hyperpods.bridge.head.comms

/** Parent installs this observer before admitting the original native launch hooks. */
internal fun ModernWechatAdapter.createOriginObserver(loader: ClassLoader): ModernWechatOriginObserver =
    ModernWechatOriginObserver(loader,
        bind = { claim, call, core, invitation ->
            onSubcallOrigin(claim.handle, core, invitation, call.member, call.type,
                call.room, call.key, call.caller, claim.accountGeneration, claim.accountUsername)
        },
        retire = ::onRetired)
