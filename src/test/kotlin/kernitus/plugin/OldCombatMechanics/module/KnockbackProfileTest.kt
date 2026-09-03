/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package kernitus.plugin.OldCombatMechanics.module

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class KnockbackProfileTest :
    StringSpec({
        "stores and exposes all profile parameters accurately" {
            val soupProfile =
                ModulePlayerKnockback.KnockbackProfile(
                    "soup",
                    0.5274,
                    0.361375,
                    0.4,
                    0.327,
                    0.0,
                )

            soupProfile.name shouldBe "soup"
            soupProfile.horizontal shouldBe 0.5274
            soupProfile.vertical shouldBe 0.361375
            soupProfile.verticalLimit shouldBe 0.4
            soupProfile.extraHorizontal shouldBe 0.327
            soupProfile.extraVertical shouldBe 0.0
        }

        "legacy profile holds standard 1.8 values" {
            val legacyProfile =
                ModulePlayerKnockback.KnockbackProfile(
                    "legacy",
                    0.4,
                    0.4,
                    0.4,
                    0.5,
                    0.1,
                )

            legacyProfile.name shouldBe "legacy"
            legacyProfile.horizontal shouldBe 0.4
            legacyProfile.vertical shouldBe 0.4
            legacyProfile.verticalLimit shouldBe 0.4
            legacyProfile.extraHorizontal shouldBe 0.5
            legacyProfile.extraVertical shouldBe 0.1
        }
    })
