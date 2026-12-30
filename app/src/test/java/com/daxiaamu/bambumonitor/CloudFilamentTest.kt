package com.daxiaamu.bambumonitor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudFilamentTest {
    @Test fun cloudJsonNullValuesNeverBecomeVisibleNullText(){
        val row=JSONObject().put("id",77)
            .put("displayName",JSONObject.NULL).put("filamentName","null")
            .put("filamentType"," PLA ").put("color",JSONObject.NULL)
            .put("deviceName","null").put("devId",JSONObject.NULL)
            .put("note","null").put("remark",JSONObject.NULL)
        val spool=requireNotNull(CloudSpool.read(row))
        assertEquals("PLA",spool.materialName)
        assertEquals("",spool.note)
        assertEquals("",spool.color)
        assertEquals("",spool.device)
        assertEquals("PLA · 拓竹官方耗材",spool.displayLabel)
        assertFalse(spool.label.contains("null",true))
    }
    @Test fun oldNullModelAndNoteFallBackToPrinterMaterial(){
        val spool=Spool(0,"PETG","FFFFFF",cloudNote="null",cloudModel="NULL")
        assertEquals("PETG · 拓竹官方耗材",spool.displayLabel)
        val empty=Spool(254,type="null",cloudNote="null",cloudModel="null")
        assertEquals("外置耗材 · 点击设置",empty.displayLabel)
    }
    @Test fun fullModelUsesFilamentNameEvenWhenDisplayNameIsColorName(){
        val row=JSONObject().put("id",88).put("displayName","玉石白")
            .put("filamentName","PLA Basic").put("filamentType","PLA").put("color","FFFFFF")
        val spool=requireNotNull(CloudSpool.read(row))
        assertEquals("PLA Basic",spool.materialName)
        assertEquals("PLA Basic · 拓竹官方耗材",spool.displayLabel)
        val petg=JSONObject().put("id",89).put("displayName","紫色")
            .put("filamentName","PETG Matte").put("filamentType","PETG").put("color","8A75D1")
        assertEquals("PETG Matte",requireNotNull(CloudSpool.read(petg)).materialName)
    }
    @Test fun configRoundTripKeepsCloudCredentialsAndBindings(){
        val source=Config(cloudEnabled=true,cloudRegion="global",cloudEmail="user@example.com",
            cloudToken="token",cloudBindings=mapOf("SN|slot-0-PLA-ABCD" to 42L))
        val restored=Config.decode(source.encode())
        assertTrue(restored.cloudEnabled)
        assertEquals("global",restored.cloudRegion)
        assertEquals("user@example.com",restored.cloudEmail)
        assertEquals("token",restored.cloudToken)
        assertEquals(42L,restored.cloudBindings["SN|slot-0-PLA-ABCD"])
    }
    @Test fun amsOfficialSetSurvivesConfigRoundTrip(){
        val source=Config(amsOfficial=setOf(0,2))
        val restored=Config.decode(source.encode())
        assertEquals(setOf(0,2),restored.amsOfficial)
        // 默认空集 = 全部 BMCU
        assertTrue(Config.decode(Config().encode()).amsOfficial.isEmpty())
    }
    @Test fun remainingForReturnsLocalStockLeft(){
        val book=FilamentBook()
        val spool=Spool(0,"PLA","EE4411")
        book.set(spool,Stock(1000,750.0))
        assertEquals(750.0,book.remainingFor(spool.stockKey)!!,0.001)
        assertEquals(null,book.remainingFor("no-such-key"))
    }
    @Test fun cloudUsageIsNotChargedTwice(){
        val spool=Spool(0,"PLA","EE4411")
        val report=Report("RUNNING","frame",0,slots=listOf(spool),tray=0,taskId="10")
        val book=FilamentBook()
        book.set(spool,Stock(1000,900.0))
        book.observe(report.copy(progress=40),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),report)
        val first=book.pendingCloudUsage(report).single()
        assertEquals(40.0,first.grams,.001)
        book.markCloudSynced(listOf(first))
        assertTrue(book.pendingCloudUsage(report).isEmpty())
        book.observe(report.copy(progress=70),2)
        val second=book.pendingCloudUsage(report).single()
        assertEquals(30.0,second.grams,.001)
    }
    private fun cloud(id:Long,device:String="SN1",ams:Int?=0,slot:Int?=0)=
        CloudSpool(id,"料卷 $id","PLA","FFFFFF",900,1000,device,device,ams,slot)
    @Test fun cloudSlotMatchUsesPrinterAmsAndSlot(){
        val printer=Printer(serial="sn1")
        val match=CloudSpoolMatcher.match(printer,1,listOf(cloud(10,"OTHER"),cloud(11,"SN1",1,1),cloud(12,"SN1",0,1)))
        assertEquals(12L,match?.id)
    }
    @Test fun manualBindingOverridesCloudSlot(){
        val printer=Printer(serial="SN1")
        val use=PendingCloudUse("task","tag-A",0,10.0)
        val result=CloudSpoolMatcher.resolve(printer,listOf(use),mapOf("SN1|tag-A" to 99L),listOf(cloud(12)))
        assertEquals(99L,result.single().cloudId)
        assertEquals(CloudMatch.MANUAL,result.single().source)
    }
    @Test fun cloudSlotMatchIsUsedWhenManualBindingIsMissing(){
        val printer=Printer(serial="SN1")
        val use=PendingCloudUse("task","tag-A",0,10.0)
        val result=CloudSpoolMatcher.resolve(printer,listOf(use),emptyMap(),listOf(cloud(12)))
        assertEquals(12L,result.single().cloudId)
        assertEquals(CloudMatch.SLOT,result.single().source)
    }
    @Test fun missingOrAmbiguousCloudSlotRequiresManualBinding(){
        val printer=Printer(serial="SN1")
        val use=PendingCloudUse("task","tag-A",0,10.0)
        listOf(emptyList(),listOf(cloud(12,"OTHER")),listOf(cloud(12),cloud(13))).forEach{spools->
            val error=runCatching{CloudSpoolMatcher.resolve(printer,listOf(use),emptyMap(),spools)}.exceptionOrNull()
            assertTrue(error is DeviceError)
        }
    }
    @Test fun twoLocalStocksCannotChargeOneCloudSpool(){
        val printer=Printer(serial="SN1")
        val uses=listOf(PendingCloudUse("task","tag-A",0,10.0),PendingCloudUse("task","tag-B",0,5.0))
        val error=runCatching{CloudSpoolMatcher.resolve(printer,uses,mapOf("SN1|tag-A" to 12L,"SN1|tag-B" to 12L),
            listOf(cloud(12)))}.exceptionOrNull()
        assertTrue(error is DeviceError)
    }
    @Test fun cloudToLocalUsesCloudWeightAndKeepsUsableTotal(){
        val local=Spool(0,"PLA","FFFFFF",capacity=1000)
        val stock=cloudLocalStock(local,cloud(12).copy(netWeight=640,total=0))
        assertEquals(1000,stock.total)
        assertEquals(640.0,stock.left,.001)
        assertEquals(64,stock.percent)
    }
    @Test fun cloudToLocalRejectsMissingWeight(){
        val error=runCatching{cloudLocalStock(Spool(0,"PLA"),cloud(12).copy(netWeight=null))}.exceptionOrNull()
        assertTrue(error is DeviceError)
    }
    @Test fun cloudNotePersistsAndDecoratesMaterialLabel(){
        var saved:String?=null
        val book=FilamentBook(){saved=it}
        val spool=Spool(0,"PETG","FFFFFF")
        book.setCloudNote(spool.stockKey,"第三方便携料盘")
        val restored=FilamentBook(saved)
        val shown=restored.decorate(Report("IDLE","",0,slots=listOf(spool))).slots.first{it.number==0}
        assertEquals("PETG · 第三方便携料盘",shown.displayLabel)
        assertEquals("第三方便携料盘",shown.cloudNote)
    }
    @Test fun cloudFullMaterialModelPersistsAndDecoratesSlotLabel(){
        var saved:String?=null
        val book=FilamentBook(){saved=it}
        val spool=Spool(0,"PETG","FFFFFF")
        book.setCloudNote(spool.stockKey,"","PETG Matte")
        val restored=FilamentBook(saved)
        val shown=restored.decorate(Report("IDLE","",0,slots=listOf(spool))).slots.single{it.number==0}
        assertEquals("PETG Matte",shown.cloudModel)
        assertEquals("PETG Matte · 拓竹官方耗材",shown.displayLabel)
    }

    @Test fun officialSpoolWithoutNoteShowsOfficialSuffix(){
        assertEquals("PLA · 拓竹官方耗材",Spool(0,"PLA").displayLabel)
        assertEquals("PLA Basic · 拓竹官方耗材",CloudSpool(1,"PLA Basic","PLA","FFFFFF",900,1000,"SN","SN",0,0).displayLabel)
    }
    @Test fun localResolutionPrefersManualAndRejectsDuplicateCloudSpool(){
        val printer=Printer(serial="SN1")
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PETG","FFFFFF")
        val resolved=CloudSpoolMatcher.resolveLocal(printer,listOf(a),mapOf("SN1|${a.stockKey}" to 99L),listOf(cloud(12),cloud(99)))
        assertEquals(99L,resolved.single().cloud.id)
        assertEquals(CloudMatch.MANUAL,resolved.single().source)
        val error=runCatching{CloudSpoolMatcher.resolveLocal(printer,listOf(a,b),
            mapOf("SN1|${a.stockKey}" to 99L,"SN1|${b.stockKey}" to 99L),listOf(cloud(99)))}.exceptionOrNull()
        assertTrue(error is DeviceError)
    }
    @Test fun emptyPromptOnlyWhenLoadedSlotBecomesEmpty(){
        val loaded=Spool(0,"PLA","FFFFFF",remain=20)
        val empty=Spool(0)
        val before=Report("RUNNING","job",10,slots=listOf(loaded),tray=0)
        val after=before.copy(slots=listOf(empty))
        assertEquals(listOf(loaded),EmptySpoolDetector.removed(before,after))
    }
    @Test fun colorChangeOrZeroRemainingDoesNotCreateEmptyPrompt(){
        val first=Spool(0,"PLA","FFFFFF",remain=1)
        val before=Report("RUNNING","job",40,slots=listOf(first),tray=0)
        val colorChange=before.copy(slots=listOf(Spool(1,"PETG","000000",remain=80)),tray=1)
        val zero=before.copy(slots=listOf(first.copy(remain=0)))
        assertTrue(EmptySpoolDetector.removed(before,colorChange).isEmpty())
        assertTrue(EmptySpoolDetector.removed(before,zero).isEmpty())
    }
    @Test fun externalPositionIsAlwaysVisibleAndEditable(){
        val empty=FilamentBook().decorate(Report("IDLE")).slots.single{it.number==254}
        assertEquals(254,empty.number)
        assertNull(empty.local)
        assertEquals("外置耗材 · 点击设置",empty.displayLabel)
        var saved:String?=null
        val book=FilamentBook(){saved=it}
        book.setExternal("PLA","FF0000",Stock(1000,760.0))
        val restored=FilamentBook(saved)
        val shown=restored.decorate(Report("IDLE")).slots.single{it.number==254}
        assertEquals("PLA",shown.type)
        assertEquals(760.0,shown.remainingGrams!!,.001)
        assertEquals(EXTERNAL_STOCK_KEY,shown.copy(type="PETG",color="FFFFFF").stockKey)
        assertTrue(restored.decorate(Report("IDLE")).hasReel(254))
    }
    @Test fun externalCloudPickerOnlyOffersUnoccupiedSpools(){
        val printer=Printer(serial="SN1")
        val free=cloud(10,"SN1",null,null)
        val external=cloud(11,"SN1",254,0)
        val inAms=cloud(12,"SN1",0,1)
        val manuallyUsed=cloud(13,"OTHER",null,null)
        val local=listOf(Spool(0,"PLA","FFFFFF"),Spool(254,"PLA","FFFFFF"))
        val bindings=mapOf("SN1|${local[0].stockKey}" to 13L,"SN1|$EXTERNAL_STOCK_KEY" to 11L)
        val available=CloudSpoolMatcher.unoccupied(printer,local,bindings,
            listOf(free,external,inAms,manuallyUsed))
        assertEquals(setOf(10L,11L),available.map{it.id}.toSet())
        assertTrue(available.single{it.id==11L}.label.endsWith(" · 外置"))
    }
    @Test fun externalCloudPickerRejectsSpoolBoundToAnotherLocalSlot(){
        val printer=Printer(serial="SN1")
        val local=listOf(Spool(0,"PLA","FFFFFF"),Spool(254,"PLA","FFFFFF"))
        val available=CloudSpoolMatcher.unoccupied(printer,local,
            mapOf("SN1|${local[0].stockKey}" to 10L),listOf(cloud(10,"OTHER",null,null)))
        assertTrue(available.isEmpty())
    }
    @Test fun selectedExternalCloudSpoolReceivesPrintUsage(){
        val printer=Printer(serial="SN1")
        val pending=PendingCloudUse("task",EXTERNAL_STOCK_KEY,254,37.0)
        val resolved=CloudSpoolMatcher.resolve(printer,listOf(pending),
            mapOf("SN1|$EXTERNAL_STOCK_KEY" to 11L),listOf(cloud(11,"SN1",254,0)))
        assertEquals(11L,resolved.single().cloudId)
        assertEquals(254,resolved.single().use.slot)
        assertEquals(37.0,resolved.single().use.grams,.001)
    }
    @Test fun externalPrintUsageIsChargedToExternalStock(){
        val book=FilamentBook()
        book.setExternal("PLA","FF0000",Stock(1000,900.0))
        val report=Report("RUNNING","external",0,tray=254,taskId="20",mapping=listOf(-1))
        book.observe(report.copy(progress=40),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),report)
        val use=book.pendingCloudUsage(report).single()
        assertEquals(254,use.slot)
        assertEquals(40.0,use.grams,.001)
        assertEquals(860.0,book.decorate(report).slots.single{it.number==254}.remainingGrams!!,.001)
    }
    @Test fun externalSlotSurvivesTaskRestore(){
        var saved:String?=null
        val book=FilamentBook(){saved=it}
        book.setExternal("PLA","FF0000",Stock(1000,900.0))
        val report=Report("RUNNING","external",0,tray=254,taskId="21",mapping=listOf(-1))
        book.observe(report.copy(progress=40),1)
        val restored=FilamentBook(saved)
        restored.attach(restored.runId(),listOf(Portion(1,100.0)),report)
        assertEquals(40.0,restored.pendingCloudUsage(report).single().grams,.001)
    }
    @Test fun selectingNewExternalRollDoesNotInheritOldTaskWatermark(){
        val book=FilamentBook()
        book.setExternal("PLA","FF0000",Stock(1000,900.0))
        val first=Report("RUNNING","first",0,tray=254,taskId="20",mapping=listOf(-1))
        book.observe(first.copy(progress=40),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),first)
        book.markCloudSynced(book.pendingCloudUsage(first))
        book.observe(first.copy(state="FINISH",progress=100),2)
        book.setExternal("PETG","00FF00",Stock(1000,1000.0))
        val second=Report("RUNNING","second",0,tray=254,taskId="21",mapping=listOf(-1))
        book.observe(second.copy(progress=40),3)
        book.attach(book.runId(),listOf(Portion(1,100.0)),second)
        assertEquals(40.0,book.pendingCloudUsage(second).single().grams,.001)
    }
    @Test fun studioJobInfersOnlyUniqueMaterialAndColorMatches(){
        val a=Spool(0,"PLA","EE4411")
        val b=Spool(1,"PETG","55AA88")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="30")
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,800.0))
        book.observe(report.copy(progress=100),1)
        book.attach(book.runId(),listOf(Portion(1,40.0),Portion(2,60.0)),report,
            listOf(Material(1,"PLA","EE4411"),Material(2,"PETG","55AA88")))
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(40.0,uses.getValue(0).grams,.001)
        assertEquals(60.0,uses.getValue(1).grams,.001)
    }
    @Test fun existingStudioUsageCanBeRepairedAfterUpgrade(){
        val a=Spool(0,"PLA","EE4411")
        val b=Spool(1,"PETG","55AA88")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="30")
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,800.0))
        book.observe(report.copy(progress=50),1)
        book.attach(book.runId(),listOf(Portion(1,40.0),Portion(2,60.0)),report)
        assertTrue(book.pendingCloudUsage(report).isEmpty())
        assertTrue(book.needsMappingRepair())
        // Upgrading while a job is running must repair the persisted usage in place.
        book.attach(book.runId(),emptyList(),report.copy(progress=50),
            listOf(Material(1,"PLA","EE4411"),Material(2,"PETG","55AA88")))
        assertFalse(book.needsMappingRepair())
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(20.0,uses.getValue(0).grams,.001)
        assertEquals(30.0,uses.getValue(1).grams,.001)
        assertEquals(880.0,book.decorate(report).slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(770.0,book.decorate(report).slots.first{it.number==1}.remainingGrams!!,.001)
    }
    @Test fun studioJobDoesNotGuessBetweenIdenticalSpools(){
        val first=Spool(0,"PLA","FFFFFF")
        val second=Spool(1,"PLA","FFFFFF")
        val report=Report("RUNNING","studio",0,slots=listOf(first,second),tray=0,taskId="31")
        val book=FilamentBook()
        book.set(first,Stock(1000,900.0))
        book.set(second,Stock(1000,800.0))
        book.observe(report.copy(progress=100),1)
        book.attach(book.runId(),listOf(Portion(1,40.0),Portion(2,60.0)),report,
            listOf(Material(1,"PLA","FFFFFF"),Material(2,"PLA","FFFFFF")))
        assertTrue(book.pendingCloudUsage(report).isEmpty())
        assertTrue(book.decorate(report).usageNote.contains("映射不完整"))
    }
    @Test fun studioInferenceNeverOverridesReportedMapping(){
        val a=Spool(0,"PLA","EE4411")
        val b=Spool(1,"PETG","55AA88")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="32",mapping=listOf(1,0))
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,800.0))
        book.observe(report.copy(progress=100),1)
        book.attach(book.runId(),listOf(Portion(1,40.0),Portion(2,60.0)),report,
            listOf(Material(1,"PLA","EE4411"),Material(2,"PETG","55AA88")))
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(40.0,uses.getValue(1).grams,.001)
        assertEquals(60.0,uses.getValue(0).grams,.001)
    }
    @Test fun studioInferenceNormalizesColorAndTypeFormatting(){
        val a=Spool(0,"PLA","EE4411")
        val b=Spool(1,"PETG","55AA88")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="33")
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,800.0))
        book.observe(report.copy(progress=100),1)
        book.attach(book.runId(),listOf(Portion(1,40.0),Portion(2,60.0)),report,
            listOf(Material(1,"pla","#ee4411ff"),Material(2,"PETG","#55aa88")))
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(40.0,uses.getValue(0).grams,.001)
        assertEquals(60.0,uses.getValue(1).grams,.001)
    }
    @Test fun observedSlotResolvesDuplicateRollWhenOnlyOneSliceFilamentMatches(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PLA","FFFFFF")
        val c=Spool(2,"PETG","0000FF")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b,c),tray=1,taskId="34")
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,1000.0))
        book.set(c,Stock(1000,1000.0))
        book.observe(report.copy(progress=30),1)
        book.attach(book.runId(),listOf(Portion(1,50.0),Portion(2,40.0)),report,
            listOf(Material(1,"PLA","FFFFFF"),Material(2,"PETG","0000FF")))
        // Duplicate white rolls cannot be matched from the slice alone.
        assertTrue(book.needsMappingRepair())
        assertEquals(900.0,book.decorate(report).slots.first{it.number==0}.remainingGrams!!,.001)
        book.observe(report.copy(progress=60),2)
        assertFalse(book.needsMappingRepair())
        assertEquals(900.0,book.decorate(report).slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(970.0,book.decorate(report).slots.first{it.number==1}.remainingGrams!!,.001)
        assertEquals(976.0,book.decorate(report).slots.first{it.number==2}.remainingGrams!!,.001)
    }
    @Test fun sameColorBackupRollSplitsUsageAndUploadsBoth(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PLA","FFFFFF")
        var saved:String?=null
        val book=FilamentBook(){saved=it}
        book.set(a,Stock(1000,80.0))
        book.set(b,Stock(1000,1000.0))
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="40")
        book.observe(report.copy(progress=0),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),report,
            listOf(Material(1,"PLA","FFFFFF")))
        book.observe(report.copy(progress=20,tray=0),2)
        book.observe(report.copy(progress=50,tray=0),3)
        // AMS automatic backup switches from A1 to the identical A2 roll at 55%.
        book.observe(report.copy(progress=55,tray=1),4)
        assertEquals(25.0,book.decorate(report).slots.first{it.number==0}.remainingGrams!!,.001)
        val restored=FilamentBook(saved)
        val finish=report.copy(state="FINISH",progress=100,tray=1)
        restored.observe(finish,5)
        assertEquals(25.0,restored.decorate(finish).slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(955.0,restored.decorate(finish).slots.first{it.number==1}.remainingGrams!!,.001)
        val uses=restored.pendingCloudUsage(finish).associateBy{it.slot}
        assertEquals(55.0,uses.getValue(0).grams,.001)
        assertEquals(45.0,uses.getValue(1).grams,.001)
        restored.markCloudSynced(restored.pendingCloudUsage(finish))
        assertTrue(restored.pendingCloudUsage(finish).isEmpty())
        // A following print on the same slots must start with fresh watermarks.
        val next=Report("RUNNING","studio2",0,slots=listOf(a,b),tray=1,taskId="41")
        restored.observe(next.copy(progress=0),10)
        restored.attach(restored.runId(),listOf(Portion(1,100.0)),next,
            listOf(Material(1,"PLA","FFFFFF")))
        restored.observe(next.copy(progress=20),11)
        assertEquals(20.0,restored.pendingCloudUsage(next).single{it.slot==1}.grams,.001)
    }
    @Test fun feedingSwitchToDifferentMaterialDoesNotSplitFilament(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PETG","0000FF")
        val report=Report("RUNNING","multi",0,slots=listOf(a,b),tray=0,taskId="42",mapping=listOf(0))
        val book=FilamentBook()
        book.set(a,Stock(1000,1000.0))
        book.set(b,Stock(1000,1000.0))
        book.observe(report.copy(progress=0),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),report,
            listOf(Material(1,"PLA","FFFFFF")))
        book.observe(report.copy(progress=50,tray=0),2)
        book.observe(report.copy(progress=100,tray=1),3)
        val shown=book.decorate(report)
        assertEquals(900.0,shown.slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(1000.0,shown.slots.first{it.number==1}.remainingGrams!!,.001)
    }
    @Test fun manualMappingRepairsUnresolvedStudioUsageAndChargesSelectedSlots(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PLA","FFFFFF")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="43")
        val book=FilamentBook()
        book.set(a,Stock(1000,1000.0))
        book.set(b,Stock(1000,1000.0))
        book.observe(report.copy(progress=40),1)
        book.attach(book.runId(),listOf(Portion(1,100.0),Portion(2,80.0)),report)
        assertTrue(book.needsMappingRepair())
        book.mapManually(report,mapOf(1 to 1,2 to 0))
        assertFalse(book.needsMappingRepair())
        val shown=book.decorate(report)
        assertEquals(968.0,shown.slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(960.0,shown.slots.first{it.number==1}.remainingGrams!!,.001)
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(32.0,uses.getValue(0).grams,.001)
        assertEquals(40.0,uses.getValue(1).grams,.001)
    }
    @Test fun manualMappingRejectsDuplicateSlotAssignment(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PLA","FFFFFF")
        val report=Report("RUNNING","studio",0,slots=listOf(a,b),tray=0,taskId="44")
        val book=FilamentBook()
        book.set(a,Stock(1000,1000.0))
        book.set(b,Stock(1000,1000.0))
        book.observe(report.copy(progress=10),1)
        book.attach(book.runId(),listOf(Portion(1,100.0),Portion(2,80.0)),report)
        assertThrows(IllegalArgumentException::class.java){book.mapManually(report,mapOf(1 to 0,2 to 0))}
        assertTrue(book.needsMappingRepair())
    }
    @Test fun cloudUsageUsesAmsMapping(){
        val a=Spool(0,"PLA","EE4411")
        val b=Spool(1,"PETG","55AA88")
        val report=Report("RUNNING","frame",0,slots=listOf(a,b),tray=0,taskId="10")
            .merge(JSONObject("""{"ams_mapping":[1,0]}"""))
        val book=FilamentBook()
        book.set(a,Stock(1000,900.0))
        book.set(b,Stock(1000,800.0))
        book.observe(report.copy(progress=100),1)
        book.attach(book.runId(),listOf(Portion(1,100.0),Portion(2,50.0)),report)
        val uses=book.pendingCloudUsage(report).associateBy{it.slot}
        assertEquals(50.0,uses.getValue(0).grams,.001)
        assertEquals(100.0,uses.getValue(1).grams,.001)
    }
    @Test fun confirmedEmptyRollStopsChargingAndBackupTakesRemainingUsage(){
        val a=Spool(0,"PLA","FFFFFF")
        val b=Spool(1,"PLA","FFFFFF")
        val report=Report("RUNNING","backup",0,slots=listOf(a,b),tray=0,taskId="45")
        val book=FilamentBook()
        book.set(a,Stock(1000,1000.0))
        book.set(b,Stock(1000,1000.0))
        book.observe(report.copy(progress=50),1)
        book.attach(book.runId(),listOf(Portion(1,100.0)),report,listOf(Material(1,"PLA","FFFFFF")))
        val switched=report.copy(tray=1)
        book.confirmEmpty(a.stockKey,0,1,switched)
        book.observe(switched.copy(progress=100),2)
        val shown=book.decorate(switched)
        assertEquals(0.0,shown.slots.first{it.number==0}.remainingGrams!!,.001)
        assertEquals(950.0,shown.slots.first{it.number==1}.remainingGrams!!,.001)
        val uses=book.pendingCloudUsage(switched)
        assertEquals(1,uses.size)
        assertEquals(1,uses.single().slot)
        assertEquals(50.0,uses.single().grams,.001)
    }
}
