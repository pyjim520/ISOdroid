package io.github.pyjim520.isodroid.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2：只读快照协议（单一格式，总行数恒为 23 + 5N）的解析边界。
 *
 * 覆盖 S01 基础字段与两端格式一致性、S02 UDC/链接组合与 vidPid 大小写鲁棒性、
 * S03 拒绝矩阵（含旧版短尾与 EXT 双 Success 格式不再接受）、
 * S04「无 MS 链接但 LUN 有介质」与「读取失败 ≠ 没有介质」的区分。
 */
class GadgetStateParserTest {

    // ---------- 协议构造 helper ----------

    /** 单个 LUN 块：5 行（LUN 标签 + lunId + backing + ro + cdrom）。 */
    private fun lunBlock(id: String, backing: String, ro: String = "0", cdrom: String = "0"): String =
        "LUN\n$id\n$backing\n$ro\n$cdrom\n"

    /**
     * 构造完整的 23 + 5N 行协议文本：
     * STATE(1) + 头部(4) + N 个 LUN 块(5N) + 设备块(11) + Framework 块(6) + Success(1)。
     */
    private fun stateRaw(
        udcBound: String = "1",
        managedLink: String = "1",
        udcState: String = "configured",
        lunCount: String? = null,
        luns: List<String> = listOf(lunBlock("0", "/storage/emulated/0/Images/windows.iso", ro = "1", cdrom = "1")),
        vendor: String = "adb",
        persistVendor: String = "adb",
        sysUsbConfigfs: String = "2",
        sysUsbConfig: String = "adb",
        adbShape: String = "FFS",
        mtpLinkCount: String = "1",
        mtpLinkForm: String = "NONE",
        ptp: String = "0",
        other: String = "0",
        vidPid: String = "0x2717:0xff48",
        persistSys: String = "adb",
        framework: List<String> = listOf("1", "MTP", "1", "NONE", "0", "1")
    ): String {
        val count = lunCount ?: luns.size.toString()
        return buildString {
            appendLine("STATE")
            appendLine(udcBound)
            appendLine(managedLink)
            appendLine(udcState)
            appendLine(count)
            luns.forEach { append(it) }
            appendLine(vendor)
            appendLine(persistVendor)
            appendLine(sysUsbConfigfs)
            appendLine(sysUsbConfig)
            appendLine(adbShape)
            appendLine(mtpLinkCount)
            appendLine(mtpLinkForm)
            appendLine(ptp)
            appendLine(other)
            appendLine(vidPid)
            appendLine(persistSys)
            framework.forEach { appendLine(it) }
            appendLine("Success")
        }
    }

    /** 协议行数：raw 以单个 \n 结尾，去掉这个分隔符后按 \n 计数。 */
    private fun protocolLineCount(raw: String): Int = raw.trimEnd('\n').split('\n').size

    private fun parse(raw: String): Result<UsbGadgetSnapshot> = GadgetStateParser.parse(raw)

    /** 临时 MTP + ADB 基线：无受管 MS 链接、单个 ffs.mtp、无 PTP/其他功能、persist.sys=adb。 */
    private fun mtpBaselineRaw(
        vidPid: String = "0x2717:0xff48",
        framework: List<String> = listOf("1", "MTP", "1", "NONE", "0", "1")
    ): String = stateRaw(
        managedLink = "0",
        luns = emptyList(),
        vendor = "",
        persistVendor = "",
        adbShape = "ADB",
        mtpLinkCount = "1",
        mtpLinkForm = "NONE",
        ptp = "0",
        other = "0",
        vidPid = vidPid,
        persistSys = "adb",
        framework = framework
    )

    /** 无 ADB 充电基线：单 ffs.mtp、persist.sys.usb.config=none、Framework 为 CHARGING。 */
    private fun noAdbBaselineRaw(
        vidPid: String = "0x2717:0xff40",
        framework: List<String> = listOf("1", "CHARGING", "1", "NONE", "0", "0")
    ): String = stateRaw(
        managedLink = "0",
        luns = emptyList(),
        vendor = "",
        persistVendor = "",
        adbShape = "NONE",
        mtpLinkCount = "1",
        mtpLinkForm = "NONE",
        ptp = "0",
        other = "0",
        vidPid = vidPid,
        persistSys = "none",
        framework = framework
    )

    /** 纯存储 F000：受管 MS 链接 + 0x05c6:0xf000，无 ADB/MTP/PTP/其他功能。 */
    private fun pureStorageRaw(
        vidPid: String = "0x05c6:0xf000",
        managedLink: String = "1",
        mtpLinkCount: String = "0",
        mtpLinkForm: String = "NONE",
        adbShape: String = "NONE",
        ptp: String = "0",
        other: String = "0",
        udcBound: String = "1"
    ): String = stateRaw(
        udcBound = udcBound,
        managedLink = managedLink,
        luns = emptyList(),
        vendor = "",
        persistVendor = "",
        adbShape = adbShape,
        mtpLinkCount = mtpLinkCount,
        mtpLinkForm = mtpLinkForm,
        ptp = ptp,
        other = other,
        vidPid = vidPid,
        persistSys = "none",
        framework = listOf("0", "", "", "UNKNOWN", "", "")
    )

    // ---------- S01：双端格式一致性基础 ----------

    @Test
    fun parsesSingleLunStandard28LineSnapshot() {
        val raw = stateRaw()
        assertEquals(28, protocolLineCount(raw))

        val snap = parse(raw).getOrThrow()
        assertTrue(snap.udcBound)
        assertTrue(snap.managedLinkPresent)
        assertEquals("configured", snap.udcState)
        assertEquals(1, snap.luns.size)
        assertEquals("0", snap.luns[0].lunId)
        assertEquals("/storage/emulated/0/Images/windows.iso", snap.luns[0].backingPath)
        assertTrue(snap.luns[0].readOnly)
        assertTrue(snap.luns[0].cdrom)
        assertTrue(snap.luns[0].hasMedia)

        assertTrue(snap.halManaged)
        assertEquals("2", snap.sysUsbConfigfs)
        assertEquals("adb", snap.sysUsbConfig)
        assertEquals(1, snap.mtpLinkCount)
        assertEquals("NONE", snap.mtpLinkForm)
        assertFalse(snap.hasLegacyGsMtp)
        assertTrue(snap.adbLinkPresent)
        assertTrue(snap.transferLinkPresent)
        assertFalse(snap.ptpLinkPresent)
        assertFalse(snap.otherFunctionPresent)
        assertEquals("0x2717:0xff48", snap.vidPid)
        assertEquals("adb", snap.persistSysUsbConfig)

        assertEquals(UnlockedUsbMode.NONE, snap.unlockedMode)
        assertEquals("MTP", snap.fwCurrentFunctions)
        assertEquals(true, snap.fwCurrentApplied)
        assertEquals(false, snap.fwScreenLocked)
        assertEquals(true, snap.fwAdbEnabled)
    }

    @Test
    fun zeroLunSnapshotIsExactly23Lines() {
        val raw = stateRaw(luns = emptyList())
        assertEquals(23, protocolLineCount(raw))

        val snap = parse(raw).getOrThrow()
        assertTrue(snap.luns.isEmpty())
        assertTrue(snap.udcBound)
        assertEquals("configured", snap.udcState)
    }

    @Test
    fun twoLunSnapshotIs33LinesAndPreservesExoticPaths() {
        val quoted = "/storage/emulated/0/Images/it's \"quoted\" 镜像 back\\slash.iso"
        val raw = stateRaw(
            luns = listOf(lunBlock("0", quoted, ro = "1", cdrom = "0"), lunBlock("1", ""))
        )
        assertEquals(33, protocolLineCount(raw))

        val snap = parse(raw).getOrThrow()
        assertEquals(listOf("0", "1"), snap.luns.map { it.lunId })
        assertEquals(listOf(quoted, ""), snap.luns.map { it.backingPath })
        assertEquals(listOf(true, false), snap.luns.map { it.hasMedia })
        assertTrue(snap.luns[0].readOnly)
        assertFalse(snap.luns[0].cdrom)
    }

    @Test
    fun keepsTrailingSpacesInBackingPathBecauseTrimWouldCorruptIt() {
        val path = "/storage/emulated/0/Images/name with trailing space "
        val snap = parse(stateRaw(luns = listOf(lunBlock("0", path)))).getOrThrow()

        assertEquals(path, snap.luns[0].backingPath)
    }

    @Test
    fun sysUsbConfigfsTwoMeansHalManagedAndOneMeansLegacy() {
        val hal = parse(stateRaw(sysUsbConfigfs = "2", sysUsbConfig = "mass_storage,adb")).getOrThrow()
        assertTrue(hal.halManaged)
        assertEquals("2", hal.sysUsbConfigfs)
        assertEquals("mass_storage,adb", hal.sysUsbConfig)

        val legacy = parse(stateRaw(sysUsbConfigfs = "1", sysUsbConfig = "adb")).getOrThrow()
        assertFalse(legacy.halManaged)
        assertEquals("1", legacy.sysUsbConfigfs)
        assertEquals("adb", legacy.sysUsbConfig)
    }

    @Test
    fun adbShapeEnumDrivesAdbLinkAndOtherFunction() {
        val none = parse(stateRaw(adbShape = "NONE")).getOrThrow()
        assertFalse("NONE 表示没有 ADB 链接", none.adbLinkPresent)

        listOf("FFS", "ADB").forEach { shape ->
            val snap = parse(stateRaw(adbShape = shape)).getOrThrow()
            assertTrue("adbShape=$shape 应视为存在 ADB 链接", snap.adbLinkPresent)
            assertFalse(snap.otherFunctionPresent)
        }

        val multiple = parse(stateRaw(adbShape = "MULTIPLE", other = "1")).getOrThrow()
        assertTrue(multiple.adbLinkPresent)
        assertTrue(multiple.otherFunctionPresent)
    }

    @Test
    fun mtpLinkFormAndCountDriveTransferAndLegacyGsPredicates() {
        data class Case(
            val count: String,
            val form: String,
            val ptp: String,
            val transfer: Boolean,
            val legacyGs: Boolean
        )

        val cases = listOf(
            Case("1", "NONE", "0", transfer = true, legacyGs = false),
            Case("0", "GS", "0", transfer = true, legacyGs = true),
            Case("0", "FFS_DANGLING", "0", transfer = true, legacyGs = false),
            Case("0", "MIXED", "0", transfer = true, legacyGs = true),
            Case("0", "NONE", "0", transfer = false, legacyGs = false),
            Case("0", "NONE", "1", transfer = true, legacyGs = false)
        )

        cases.forEach { case ->
            val snap = parse(
                stateRaw(mtpLinkCount = case.count, mtpLinkForm = case.form, ptp = case.ptp)
            ).getOrThrow()
            val label = "count=${case.count} form=${case.form} ptp=${case.ptp}"
            assertEquals(label, case.transfer, snap.transferLinkPresent)
            assertEquals(label, case.legacyGs, snap.hasLegacyGsMtp)
            assertEquals(case.ptp == "1", snap.ptpLinkPresent)
        }
    }

    @Test
    fun pureStorageIsSharingButExtraMtpLinksDisqualifyIt() {
        val pure = parse(pureStorageRaw()).getOrThrow()
        assertTrue(pure.isSharing)
        assertTrue(pure.hasPureStorageLink)
        assertTrue(pure.isPureStorage)
        assertFalse(pure.adbLinkPresent)
        assertFalse(pure.transferLinkPresent)

        val withMtp = parse(pureStorageRaw(mtpLinkCount = "1")).getOrThrow()
        assertFalse("存在 ffs.mtp 时不是纯存储共享", withMtp.isSharing)
        assertTrue(withMtp.transferLinkPresent)

        val withGs = parse(pureStorageRaw(mtpLinkForm = "GS")).getOrThrow()
        assertFalse("存在 mtp.gs0 时不是纯存储共享", withGs.isSharing)
        assertTrue(withGs.hasLegacyGsMtp)
    }

    // ---------- S02：UDC / 链接组合与大小写鲁棒性 ----------

    @Test
    fun udcBoundAndUdcStateAreParsedIndependently() {
        val configured = parse(stateRaw(udcBound = "1", udcState = "configured")).getOrThrow()
        assertTrue(configured.udcBound)
        assertEquals("configured", configured.udcState)

        val addressed = parse(stateRaw(udcBound = "1", udcState = "addressed")).getOrThrow()
        assertTrue(addressed.udcBound)
        assertEquals("addressed", addressed.udcState)

        val unbound = parse(stateRaw(udcBound = "0", udcState = "")).getOrThrow()
        assertFalse(unbound.udcBound)
        assertEquals("", unbound.udcState)

        val boundNoHost = parse(stateRaw(udcBound = "1", udcState = "")).getOrThrow()
        assertTrue("已绑定但主机尚未枚举时 udcState 仍可为空", boundNoHost.udcBound)
        assertEquals("", boundNoHost.udcState)
    }

    @Test
    fun temporaryMtpBaselineMatchesVidPidIgnoringCase() {
        val snap = parse(mtpBaselineRaw(vidPid = "0x2717:0XFF40")).getOrThrow()

        assertEquals("0x2717:0xff40", snap.vidPid)
        assertTrue(snap.isHalTemporaryMtpBaseline)
        assertTrue(snap.halMtpBaselineRestored("0x2717:0xFF40"))
        assertFalse(snap.halMtpBaselineRestored("0x2717:0xff48"))
    }

    @Test
    fun noAdbChargingBaselineMatchesVidPidIgnoringCase() {
        val snap = parse(noAdbBaselineRaw(vidPid = "0x2717:0xFF40")).getOrThrow()

        assertEquals("0x2717:0xff40", snap.vidPid)
        assertFalse(snap.adbLinkPresent)
        assertTrue(snap.isHalNoAdbPhysicalCandidate)
        assertTrue(snap.isHalNoAdbBaseline)
        assertTrue(snap.halNoAdbBaselineRestored("0x2717:0xFF40", "", "none", "CHARGING"))
        assertFalse(snap.halNoAdbBaselineRestored("0x2717:0xFF40", "", "none", "MTP"))

        val wrongPid = parse(noAdbBaselineRaw(vidPid = "0x2717:0xff48")).getOrThrow()
        assertFalse(wrongPid.isHalNoAdbPhysicalCandidate)
    }

    @Test
    fun pureStorageLinkRequiresF000VidPidIgnoringCase() {
        val f000 = parse(pureStorageRaw(vidPid = "0x05C6:0xF000")).getOrThrow()
        assertEquals("0x05c6:0xf000", f000.vidPid)
        assertTrue(f000.hasPureStorageLink)

        val notF000 = parse(pureStorageRaw(vidPid = "0x18d1:0x4e11")).getOrThrow()
        assertFalse(notF000.hasPureStorageLink)
        assertFalse(notF000.isPureStorage)
    }

    @Test
    fun pureStorageLinkRequiresItsOwnAttributeSet() {
        fun frame(
            vendor: String = "",
            persistVendor: String = "",
            persistSys: String = "none",
            adbShape: String = "NONE",
            mtpLinkCount: String = "0",
            ptp: String = "0",
            other: String = "0",
            managedLink: String = "1",
            udcBound: String = "1"
        ): UsbGadgetSnapshot = parse(
            stateRaw(
                udcBound = udcBound,
                managedLink = managedLink,
                luns = emptyList(),
                vendor = vendor,
                persistVendor = persistVendor,
                adbShape = adbShape,
                mtpLinkCount = mtpLinkCount,
                ptp = ptp,
                other = other,
                vidPid = "0x05c6:0xf000",
                persistSys = persistSys,
                framework = listOf("0", "", "", "UNKNOWN", "", "")
            )
        ).getOrThrow()

        val good = frame()
        assertTrue(good.hasPureStorageLink)
        assertTrue(good.isPureStorage)

        // X02：设备范围与 HAL 属性任一不匹配，都不得把该帧当成本应用的纯存储共享。
        val mismatches = listOf(
            "vendor 覆盖非空" to frame(vendor = "mass_storage"),
            "persist.vendor 覆盖非空" to frame(persistVendor = "adb"),
            "persist.sys 不是 none" to frame(persistSys = "adb"),
            "出现 ADB 链接" to frame(adbShape = "FFS"),
            "多出 ffs.mtp 链接" to frame(mtpLinkCount = "1"),
            "出现 PTP 链接" to frame(ptp = "1"),
            "出现其他 function" to frame(other = "1"),
            "受管链接不在" to frame(managedLink = "0")
        )
        for ((name, snap) in mismatches) {
            assertFalse("$name：不得当作纯存储链接", snap.hasPureStorageLink)
            assertFalse("$name：不得当作已发布纯存储共享", snap.isPureStorage)
        }

        // UDC 未绑定：链接形态仍如实报告，但绝不算已发布共享。
        val unbound = frame(udcBound = "0")
        assertTrue("UDC 未绑定时链接事实仍如实报告", unbound.hasPureStorageLink)
        assertFalse("UDC 未绑定不算已发布共享", unbound.isPureStorage)
    }

    // ---------- S03：拒绝矩阵 ----------

    @Test
    fun rejectsInputsWhoseFirstLineIsNotState() {
        assertTrue("空串", parse("").isFailure)
        assertTrue("无 STATE 行", parse("1\n1\nconfigured\n0\nSuccess\n").isFailure)
        assertTrue("头部前多一行诊断", parse("[isodroid] probing\n" + stateRaw()).isFailure)
        assertTrue("头部前多一行空行", parse("\n" + stateRaw()).isFailure)
        assertTrue("STATE 大小写错误", parse(stateRaw().replaceFirst("STATE\n", "state\n")).isFailure)
    }

    @Test
    fun rejectsAlteredTailLineCountOrTrailer() {
        val raw = stateRaw()
        assertTrue("末尾多一空行", parse(raw + "\n").isFailure)
        assertTrue("末尾多一个 Success", parse(raw + "Success\n").isFailure)
        assertTrue("缺少 Success", parse(raw.removeSuffix("Success\n")).isFailure)
        assertTrue("Success 拼写错误", parse(raw.removeSuffix("Success\n") + "Succe").isFailure)
    }

    @Test
    fun rejectsLegacySevenLineTailFormatWithoutExt() {
        val raw = "STATE\n1\n0\nconfigured\n1\nLUN\n0\n\n1\n0\n\n\n0\n1\n0\n0\nSuccess\n"

        assertTrue("旧的 7 行短尾格式不再接受", parse(raw).isFailure)
    }

    @Test
    fun rejectsLegacyExtDoubleSuccessFormat() {
        val legacy = buildString {
            appendLine("STATE")
            appendLine("1")
            appendLine("0")
            appendLine("configured")
            appendLine("1")
            append(lunBlock("0", "/a/x.iso"))
            appendLine("")
            appendLine("")
            appendLine("1")
            appendLine("1")
            appendLine("0")
            appendLine("0x2717:0xff48")
            appendLine("0")
            appendLine("Success")
            appendLine("EXT")
            listOf("1", "0", "adb", "1", "MTP", "1", "NONE", "false", "1").forEach { appendLine(it) }
            appendLine("EndEXT")
            appendLine("Success")
        }
        assertEquals(30, protocolLineCount(legacy))

        assertTrue("旧 EXT/EndEXT 双 Success 格式不再接受", parse(legacy).isFailure)
    }

    @Test
    fun rejectsInvalidLunCountValues() {
        listOf("-1", "abc", "+1", "1.0", " 1", "", "1 ").forEach { count ->
            assertTrue("lunCount='$count'", parse(stateRaw(lunCount = count)).isFailure)
        }
    }

    @Test
    fun rejectsLunCountThatDisagreesWithLunBlocks() {
        assertTrue("声明 2 个实际 1 个", parse(stateRaw(lunCount = "2")).isFailure)
        assertTrue("声明 0 个实际 1 个", parse(stateRaw(lunCount = "0")).isFailure)
    }

    @Test
    fun rejectsInvalidLunTagAndLunIds() {
        assertTrue("LUN 标签大小写错误", parse(stateRaw().replaceFirst("LUN\n", "lun\n")).isFailure)

        listOf("", "lun0", "-1", "1 ", " 1").forEach { id ->
            assertTrue(
                "lunId='$id'",
                parse(stateRaw(luns = listOf(lunBlock(id, "/a/x.iso")))).isFailure
            )
        }
    }

    @Test
    fun rejectsDuplicateLunIds() {
        val duplicated = stateRaw(
            luns = listOf(lunBlock("0", "/a/one.iso"), lunBlock("0", "/a/two.iso"))
        )
        assertTrue("重复 lunId='0'", parse(duplicated).isFailure)

        val numericallyEqual = stateRaw(
            luns = listOf(lunBlock("0", "/a/one.iso"), lunBlock("00", "/a/two.iso"))
        )
        assertTrue("数值相同的 lunId='0' 与 '00'", parse(numericallyEqual).isFailure)
    }

    @Test
    fun rejectsNonStrictBooleanBitsInEveryPosition() {
        val dirty = listOf("true", "false", "yes", "2", " 1", "1 ")
        dirty.forEach { bit ->
            assertTrue("udcBound='$bit'", parse(stateRaw(udcBound = bit)).isFailure)
            assertTrue(
                "ro='$bit'",
                parse(stateRaw(luns = listOf(lunBlock("0", "/a/x.iso", ro = bit)))).isFailure
            )
            assertTrue(
                "cdrom='$bit'",
                parse(stateRaw(luns = listOf(lunBlock("0", "/a/x.iso", cdrom = bit)))).isFailure
            )
            assertTrue("ptpLinkPresent='$bit'", parse(stateRaw(ptp = bit)).isFailure)
            assertTrue("otherFunctionPresent='$bit'", parse(stateRaw(other = bit)).isFailure)
        }
    }

    @Test
    fun rejectsInvalidAdbShapeAndMtpLinkFormEnums() {
        listOf("ffs", "", "NONE ", "MIXED").forEach { shape ->
            assertTrue("adbShape='$shape'", parse(stateRaw(adbShape = shape)).isFailure)
        }
        listOf("BOTH", "gs", "", "NONE ").forEach { form ->
            assertTrue("mtpLinkForm='$form'", parse(stateRaw(mtpLinkForm = form)).isFailure)
        }
    }

    @Test
    fun rejectsNonNumericMtpLinkCount() {
        listOf("-1", "1.0", "x", "", "+1", " 1").forEach { count ->
            assertTrue("mtpLinkCount='$count'", parse(stateRaw(mtpLinkCount = count)).isFailure)
        }
    }

    @Test
    fun rejectsMalformedFrameworkBlockForInvalidFwValid() {
        listOf(
            listOf("0", "", "", "NONE", "", ""),
            listOf("0", "MTP", "", "UNKNOWN", "", ""),
            listOf("0", "", "1", "UNKNOWN", "", ""),
            listOf("0", "", "", "UNKNOWN", "0", ""),
            listOf("0", "", "", "UNKNOWN", "", "1")
        ).forEach { framework ->
            assertTrue("fwValid=0 占位必须精确，实际=$framework", parse(stateRaw(framework = framework)).isFailure)
        }

        listOf("2", "", "yes", " 1").forEach { fwValid ->
            assertTrue(
                "fwValid='$fwValid'",
                parse(stateRaw(framework = listOf(fwValid, "MTP", "1", "NONE", "0", "1"))).isFailure
            )
        }
    }

    @Test
    fun fwValidZeroMapsFrameworkFieldsToUnknownAndNulls() {
        val snap = parse(stateRaw(framework = listOf("0", "", "", "UNKNOWN", "", ""))).getOrThrow()

        assertEquals(UnlockedUsbMode.UNKNOWN, snap.unlockedMode)
        assertNull(snap.fwCurrentFunctions)
        assertNull(snap.fwCurrentApplied)
        assertNull(snap.fwScreenLocked)
        assertNull(snap.fwAdbEnabled)
    }

    @Test
    fun fwValidOneAcceptsOtherCurrentFunctionsButRejectsDirtyValues() {
        val other = parse(stateRaw(framework = listOf("1", "OTHER", "1", "NONE", "0", "1"))).getOrThrow()
        assertEquals("OTHER", other.fwCurrentFunctions)

        listOf("", "RNDIS", "mtp", " MTP", "MTP ").forEach { cur ->
            assertTrue(
                "fwCurrentFunctions='$cur'",
                parse(stateRaw(framework = listOf("1", cur, "1", "NONE", "0", "1"))).isFailure
            )
        }
    }

    @Test
    fun fwValidOneRequiresStrictFlagsAndUnlockedEnum() {
        listOf("true", "").forEach { applied ->
            assertTrue(
                "fwCurrentApplied='$applied'",
                parse(stateRaw(framework = listOf("1", "MTP", applied, "NONE", "0", "1"))).isFailure
            )
        }
        listOf("", "NONE ", "MAYBE").forEach { unlocked ->
            assertTrue(
                "unlockedMode='$unlocked'",
                parse(stateRaw(framework = listOf("1", "MTP", "1", unlocked, "0", "1"))).isFailure
            )
        }
        listOf("false", "").forEach { locked ->
            assertTrue(
                "fwScreenLocked='$locked'",
                parse(stateRaw(framework = listOf("1", "MTP", "1", "NONE", locked, "1"))).isFailure
            )
        }
        listOf("", "true").forEach { adb ->
            assertTrue(
                "fwAdbEnabled='$adb'",
                parse(stateRaw(framework = listOf("1", "MTP", "1", "NONE", "0", adb))).isFailure
            )
        }
    }

    @Test
    fun fwValidOneMapsUnlockedModesAndBlocksMtpBaselineForNonZeroOrUnknown() {
        val nonZero = parse(stateRaw(framework = listOf("1", "MTP", "1", "NON_ZERO", "0", "1"))).getOrThrow()
        assertEquals(UnlockedUsbMode.NON_ZERO, nonZero.unlockedMode)

        val unknown = parse(stateRaw(framework = listOf("1", "MTP", "1", "UNKNOWN", "0", "1"))).getOrThrow()
        assertEquals(UnlockedUsbMode.UNKNOWN, unknown.unlockedMode)
        assertEquals("MTP", unknown.fwCurrentFunctions)

        val baselineNonZero = parse(
            mtpBaselineRaw(framework = listOf("1", "MTP", "1", "NON_ZERO", "0", "1"))
        ).getOrThrow()
        assertFalse(baselineNonZero.isHalTemporaryMtpBaseline)

        val baselineLocked = parse(
            mtpBaselineRaw(framework = listOf("1", "MTP", "1", "NONE", "1", "1"))
        ).getOrThrow()
        assertFalse(baselineLocked.isHalTemporaryMtpBaseline)

        val baselineNoAdb = parse(
            mtpBaselineRaw(framework = listOf("1", "MTP", "1", "NONE", "0", "0"))
        ).getOrThrow()
        assertFalse(baselineNoAdb.isHalTemporaryMtpBaseline)
    }

    @Test
    fun rejectsScriptErrorOutputWithReason() {
        val err = "Error: Cannot read LUN 0 file node"

        val onlyError = parse("$err\n")
        assertTrue(onlyError.isFailure)
        assertEquals(err, onlyError.exceptionOrNull()?.message)

        val afterHeader = parse("STATE\n1\n0\nconfigured\n1\n$err\n")
        assertTrue("STATE 头后紧跟 Error 行也必须整份失败", afterHeader.isFailure)
        assertEquals(err, afterHeader.exceptionOrNull()?.message)
    }

    // ---------- S04：无 MS 链接但 LUN 有介质 / 读取失败区分 ----------

    @Test
    fun noManagedLinkStillReportsOccupiedLunAndReadFailureIsDistinctFromEmptyBacking() {
        val withMedia = parse(stateRaw(managedLink = "0")).getOrThrow()
        assertFalse(withMedia.managedLinkPresent)
        assertEquals(1, withMedia.luns.size)
        assertTrue("无受管链接时介质占用仍必须可见", withMedia.luns[0].hasMedia)
        assertFalse(withMedia.isSharing)

        val emptySlot = parse(stateRaw(managedLink = "0", luns = listOf(lunBlock("0", "")))).getOrThrow()
        assertFalse(emptySlot.luns[0].hasMedia)
        assertEquals("", emptySlot.luns[0].backingPath)
        assertFalse(emptySlot.isSharing)

        val failed = parse("STATE\n1\n0\nconfigured\n1\nError: Cannot read LUN 0 file node\n")
        assertTrue("读取失败不能降级成空 backing", failed.isFailure)
    }

    @Test
    fun parsesGoldenStdoutProducedByRealShellScript() {
        fun golden(name: String): String =
            checkNotNull(javaClass.classLoader?.getResourceAsStream("golden/$name"))
                .bufferedReader(Charsets.UTF_8).use { it.readText() }

        val halCharge = GadgetStateParser.parse(golden("hal_no_adb_charge_n1.txt")).getOrThrow()
        assertTrue(halCharge.halManaged)
        assertTrue(halCharge.isHalNoAdbBaseline)
        assertEquals("CHARGING", halCharge.fwCurrentFunctions)
        assertEquals("0x2717:0xff40", halCharge.vidPid)
        assertEquals("none", halCharge.persistSysUsbConfig)
        assertTrue(halCharge.transferLinkPresent)

        val casGs = GadgetStateParser.parse(golden("legacy_cas_gs_n1.txt")).getOrThrow()
        assertFalse(casGs.halManaged)
        assertEquals("1", casGs.sysUsbConfigfs)
        assertEquals("mtp,adb", casGs.sysUsbConfig)
        assertEquals("GS", casGs.mtpLinkForm)
        assertTrue(casGs.hasLegacyGsMtp)
        assertTrue(casGs.transferLinkPresent)
        assertTrue(casGs.adbLinkPresent)
        assertEquals("0x2717:0xff48", casGs.vidPid)
        assertEquals(null, casGs.fwCurrentFunctions)

        val dangling = GadgetStateParser.parse(golden("dangling_ffs_mtp_n1.txt")).getOrThrow()
        assertFalse(dangling.halManaged)
        assertEquals("FFS_DANGLING", dangling.mtpLinkForm)
        assertFalse(dangling.hasLegacyGsMtp)
        assertTrue(dangling.transferLinkPresent)
    }
}
