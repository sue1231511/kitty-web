package app.kitty

import app.kitty.ui.blurCoverage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuShadowTest {
    // 期望值是高斯误差函数的权威值；菜单阴影的 blur 是 32dp = 64px。
    @Test fun edgeOfBlurredShapeIsHalfCovered() {
        assertEquals(.5f, blurCoverage(0.0, 64.0), 1e-6f)
    }

    @Test fun coverageFallsOffLikeAGaussian() {
        assertEquals(.15865525f, blurCoverage(32.0, 64.0), 1e-6f)
        assertEquals(.84134475f, blurCoverage(-32.0, 64.0), 1e-6f)
    }

    // 离形状 2.5σ 处几乎全透明。这里曾把 erfc 写成 erf，最外一层一上来就是峰值，整片阴影糊成一块均匀灰板。
    @Test fun farEdgeOfShadowIsNearlyTransparent() {
        assertTrue(blurCoverage(80.0, 64.0) < .01f)
    }
}
