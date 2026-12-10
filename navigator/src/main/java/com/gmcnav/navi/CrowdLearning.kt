package com.gmcnav.navi

import com.gmcnav.navi.core.RadioSample

object CrowdLearning {
    @Volatile var sink: ((RadioSample) -> Unit)? = null
}
