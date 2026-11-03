package org.atlas.prototype.infrastructure.persistence.migration

import org.junit.Test

class SourceQuiescenceGateTest {
    @Test fun gateCanGrantAndReleaseAnExclusiveLease() {
        val gate = FairSourceQuiescenceGate()
        gate.acquire(100).close()
    }
}
