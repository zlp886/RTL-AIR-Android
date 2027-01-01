package com.example.zlprtl.sdr

/** A memory channel of the airband receiver. All of them are AM. */
data class AirbandChannel(val number: Int, val hz: Int, val name: String)

/**
 * Channels 24 to 87 of the user's frequency sheet: Tokyo (Haneda) and Narita airports.
 * Kept exactly as listed there, including frequencies that appear under more than one name.
 */
object AirbandChannels {

    val ALL = listOf(
        AirbandChannel(24, 121_825_000, "羽田CLR"),
        AirbandChannel(25, 121_875_000, "羽田CLR"),
        AirbandChannel(26, 121_225_000, "羽田GND"),
        AirbandChannel(27, 121_700_000, "羽田GND2"),
        AirbandChannel(28, 121_625_000, "羽田GND3"),
        AirbandChannel(29, 121_975_000, "羽田GND4"),
        AirbandChannel(30, 118_100_000, "羽田TWR"),
        AirbandChannel(31, 118_800_000, "羽田TWR2"),
        AirbandChannel(32, 124_350_000, "羽田TWR3"),
        AirbandChannel(33, 118_575_000, "羽田TWR4"),
        AirbandChannel(34, 118_725_000, "羽田TWR5"),
        AirbandChannel(35, 126_200_000, "羽田TWR"),
        AirbandChannel(36, 236_800_000, "羽田TWR"),
        AirbandChannel(37, 243_000_000, "羽田TWR"),
        AirbandChannel(38, 118_800_000, "羽田TWR6"),
        AirbandChannel(39, 124_750_000, "羽田TCA"),
        AirbandChannel(40, 128_800_000, "羽田ATS"),
        AirbandChannel(41, 119_100_000, "羽田APP"),
        AirbandChannel(42, 119_400_000, "羽田AP2"),
        AirbandChannel(43, 119_700_000, "羽田AP3"),
        AirbandChannel(44, 124_400_000, "羽田AP4"),
        AirbandChannel(45, 127_700_000, "羽田AP5"),
        AirbandChannel(46, 243_000_000, "羽田AP6"),
        AirbandChannel(47, 362_300_000, "羽田RDR"),
        AirbandChannel(48, 120_200_000, "羽田RDR"),
        AirbandChannel(49, 121_500_000, "羽田RDR"),
        AirbandChannel(50, 125_525_000, "羽田RDR"),
        AirbandChannel(51, 119_600_000, "羽田DEP"),
        AirbandChannel(52, 243_000_000, "羽田DEP2"),
        AirbandChannel(53, 127_600_000, "羽田DEP3"),
        AirbandChannel(54, 124_200_000, "羽田DEP4"),
        AirbandChannel(55, 120_800_000, "羽田DEP5"),
        AirbandChannel(56, 126_000_000, "羽田DEP6"),
        AirbandChannel(57, 127_600_000, "羽田DEP7"),
        AirbandChannel(58, 121_650_000, "成田CLR"),
        AirbandChannel(59, 121_900_000, "成田CLR"),
        AirbandChannel(60, 121_850_000, "成田GND"),
        AirbandChannel(61, 121_950_000, "成田GND2"),
        AirbandChannel(62, 121_600_000, "成田RMP"),
        AirbandChannel(63, 121_750_000, "成田RMP2"),
        AirbandChannel(64, 118_200_000, "成田TWR1"),
        AirbandChannel(65, 118_350_000, "成田TWR2"),
        AirbandChannel(66, 121_500_000, "成田TWR3"),
        AirbandChannel(67, 126_200_000, "成田TWR4"),
        AirbandChannel(68, 122_700_000, "成田TWR5"),
        AirbandChannel(69, 236_800_000, "成田TWR6"),
        AirbandChannel(70, 243_000_000, "成田DEP1"),
        AirbandChannel(71, 119_600_000, "成田DEP2"),
        AirbandChannel(72, 124_200_000, "成田DEP3"),
        AirbandChannel(73, 127_700_000, "成田DEP4"),
        AirbandChannel(74, 124_400_000, "成田APP1"),
        AirbandChannel(75, 125_800_000, "成田APP2"),
        AirbandChannel(76, 124_400_000, "成田APP3"),
        AirbandChannel(77, 119_600_000, "成田RDR"),
        AirbandChannel(78, 120_200_000, "成田RDR2"),
        AirbandChannel(79, 120_600_000, "成田RDR3"),
        AirbandChannel(80, 121_500_000, "成田RDR4"),
        AirbandChannel(81, 125_525_000, "成田RDR5"),
        AirbandChannel(82, 125_800_000, "成田RDR6"),
        AirbandChannel(83, 243_000_000, "成田RDR7"),
        AirbandChannel(84, 362_300_000, "成田RDR4"),
        AirbandChannel(85, 119_450_000, "成田TCA"),
        AirbandChannel(86, 246_100_000, "成田TCA2"),
        AirbandChannel(87, 128_250_000, "成田ATIS"),
    )

    val DEFAULT = ALL.first()
}
