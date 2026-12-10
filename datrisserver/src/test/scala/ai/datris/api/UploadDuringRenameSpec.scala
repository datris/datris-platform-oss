package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.testsupport.GlobalStateFixture
import ai.datris.auth.ScopeDenialFixtures
import ai.datris.controller.StreamNotifierSeams
import ai.datris.controller.StreamNotifierSeams.{chain, text, StoreLessStatusUtil}
import ai.datris.model._
import com.google.gson.JsonParser
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.io.ByteArrayInputStream
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap
import scala.collection.JavaConverters._

/** Story: A pipeline renamed while a tap run or upload is in flight
  * (plans/stories/pipeline-rename-during-tap-run.md), PART 1, Acceptance
  * bullet 3 (`UploadDuringRenameSpec`), D4: uploads are not followed. An
  * upload whose pipeline P is renamed to Q after the route's own check
  * answers 409 `{"error": "Pipeline P was renamed to Q while this upload was
  * in progress; nothing was loaded. Send the file to Q."}`; with no alias
  * (deleted, or listed by several pipelines) the existing not-registered
  * refusal is returned.
  *
  * `POST /api/v1/pipeline/upload` reads MongoDB before anything else, so it
  * cannot be driven end to end here. Covered instead:
  *  - the answer, through a pure helper the route calls when the notifier
  *    throws `PipelineNotStoredException` (seam, Part 1; reflection keeps
  *    this file compiling before it exists):
  *    {{{
  *    object FileUploadAPIController {
  *      // P not stored any more: 409 D4 when PipelineAliases.ownerOf(P, all) is another live
  *      // pipeline, else exactly today's not-registered answer (500, errorBody of the
  *      // IllegalArgumentException the route throws at L123-124).
  *      private[api] def notStoredAnswer(pipeline: String, all: Seq[PipelineConfig]): ResponseEntity[String]
  *    }
  *    }}}
  *  - "submits no job": the notifier the route hands the file to throws
  *    before any JobContext exists (the StreamNotifier seam of
  *    [[StreamNotifierSeams]]), and nothing is added to GlobalJobContext;
  *  - that the route maps the exception to the helper (source scan).
  * The route end to end (a rename landing while the multipart is staged) is
  * E2E-ONLY.
  */
class UploadDuringRenameSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    private val root: Path = Files.createTempDirectory("upload-during-rename-spec")
    private val env: DatrisEnvironment = ScopeDenialFixtures.auditEnv().copy(tempDir = root.toString)
    private var savedValues: DatrisEnvironment = _

    override def beforeEach(): Unit = {
        savedValues = DatrisEnvironment.values
        GlobalStateFixture.installEnv(env)
    }

    override def afterEach(): Unit = GlobalStateFixture.installEnv(savedValues)

    private def pipeline(name: String, previous: Seq[String] = Nil): PipelineConfig = PipelineConfig(
        name = name,
        catalog = "Sales",
        createdByKeyLabel = "someone",
        previousNames = if (previous.isEmpty) null else new java.util.ArrayList[String](previous.asJava),
        source = Source(
            schemaProperties = SchemaProperties("db", new java.util.ArrayList[SchemaField]()),
            fileAttributes = FileAttributes(jsonAttributes = JsonAttributes())
        ),
        destination = Destination(database = Database(dbName = "datris", schema = "public", table = "rn_rows", usePostgres = true))
    )

    private def notStoredAnswer(name: String, all: Seq[PipelineConfig]): ResponseEntity[String] = {
        val m = FileUploadAPIController.getClass.getDeclaredMethods
            .find(m => m.getName.endsWith("notStoredAnswer") && m.getParameterCount == 2)
            .getOrElse(
                fail("seam missing (Part 1): FileUploadAPIController.notStoredAnswer(pipeline: String, all: Seq[PipelineConfig]): ResponseEntity[String]")
            )
        m.setAccessible(true)
        val allArg: AnyRef =
            if (classOf[java.util.List[_]].isAssignableFrom(m.getParameterTypes()(1))) new java.util.ArrayList[PipelineConfig](all.asJava) else all.toList
        try m.invoke(FileUploadAPIController, name, allArg).asInstanceOf[ResponseEntity[String]]
        catch { case e: InvocationTargetException => throw e.getCause }
    }

    private def errorOf(r: ResponseEntity[String]): String = JsonParser.parseString(r.getBody).getAsJsonObject.get("error").getAsString

    private def d4(p: String, q: String): String =
        "Pipeline " + p + " was renamed to " + q + " while this upload was in progress; nothing was loaded. Send the file to " + q + "."

    /** Today's answer when the route finds no pipeline (L123-124, through the route's catch). */
    private def notRegistered(p: String): ResponseEntity[String] =
        ResponseEntity
            .status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
            .body[String](
                QueryAPIController.errorBody(
                    new IllegalArgumentException("Pipeline '" + p + "' is not registered. Use POST /api/v1/pipeline to register it first.")
                )
            )

    private def source(rel: String): String = {
        val file = Seq(java.nio.file.Paths.get(rel), java.nio.file.Paths.get("datrisserver", rel))
            .find(java.nio.file.Files.isRegularFile(_)).getOrElse(fail(rel + " not found"))
        new String(java.nio.file.Files.readAllBytes(file), StandardCharsets.UTF_8)
    }

    test("an upload whose pipeline is renamed after the route's check answers 409 naming the new name and submits no job") {
        val r = notStoredAnswer("rn_p", Seq(pipeline("rn_q", previous = Seq("rn_p")), pipeline("rn_other")))
        assert(r.getStatusCode.value == 409, r.toString)
        assert(errorOf(r) == d4("rn_p", "rn_q"), r.getBody)
        // A chain names the pipeline's current name.
        val chained = notStoredAnswer("rn_p", Seq(pipeline("rn_r", previous = Seq("rn_p", "rn_q"))))
        assert(chained.getStatusCode.value == 409 && errorOf(chained) == d4("rn_p", "rn_r"), chained.getBody)

        // The lane the route hands the file to refuses before any job exists.
        val su = new StoreLessStatusUtil(new ConcurrentHashMap[String, String]())
        val sn = StreamNotifierSeams.notifier(su, (_: String) => null, (_: String, _: PipelineMetadata) => ()).getOrElse(fail(StreamNotifierSeams.SeamMissing))
        val jobsBefore = GlobalJobContext.synchronized(GlobalJobContext.getAll.size)
        val bytes = """[{"id":1}]""".getBytes(StandardCharsets.UTF_8)
        val e = intercept[Exception](sn.process(new ByteArrayInputStream(bytes), bytes.length.toLong, "upload.json", "rn_p", null, null))
        assert(chain(e).exists(_.getClass.getSimpleName == "PipelineNotStoredException"), "the route can tell the case apart: " + text(e))
        assert(GlobalJobContext.synchronized(GlobalJobContext.getAll.size) == jobsBefore, "no job was submitted")

        // The route answers that exception with the helper, over the stored pipelines.
        val route = source("src/main/scala/ai/datris/api/FileUploadAPIController.scala")
        val body = route.substring(route.indexOf("def uploadRawFile("), route.indexOf("def generateAiPipeline("))
        assert(
            body.contains("PipelineNotStoredException") && body.contains("notStoredAnswer("),
            "uploadRawFile maps PipelineNotStoredException to notStoredAnswer"
        )
    }

    test("with no alias the existing not-registered refusal is returned") {
        for (
            (what, all) <- Seq(
                "deleted" -> Seq(pipeline("rn_other")),
                "nothing stored" -> Nil,
                "listed by two pipelines" -> Seq(pipeline("rn_q1", previous = Seq("rn_p")), pipeline("rn_q2", previous = Seq("rn_p")))
            )
        ) {
            val r = notStoredAnswer("rn_p", all)
            val expected = notRegistered("rn_p")
            withClue(what + ": ") {
                assert(r.getStatusCode == expected.getStatusCode, r.toString)
                assert(r.getBody == expected.getBody, r.getBody)
                assert(!r.getBody.contains("Internal error") && !r.getBody.contains("NoSQL table"), r.getBody)
            }
        }
    }

    // ================================================================ pins: pass today and after

    test("pin (passes today and after): a rename while a job is listed is still refused 409 as on v1.66.0") {
        val full = ResolvedKey(None, "full", Nil, isLegacyFullAccess = true)
        val req = ScopeDenialFixtures.request(full, "POST", "/api/v1/pipelines/rn_p/rename")._1
        for (state <- Seq(INITIALIZED, PROCESSING)) {
            val r = PipelineAPIController.renameRefusal(req, "rn_p", "rn_q", pipeline("rn_p"), null, Seq("rn_p" -> state), ucStateExists = false)
            assert(r.isDefined && r.get.getStatusCode.value == 409, state + ": " + r)
            assert(errorOf(r.get) == "Pipeline rn_p has a job running; rename it once the job has finished", r.get.getBody)
        }
        assert(PipelineAPIController.renameRefusal(req, "rn_p", "rn_q", pipeline("rn_p"), null, Seq("rn_p" -> COMPLETED), ucStateExists = false).isEmpty)
    }

    test("pin (passes today and after): a pipeline that is not configured still reads 'is not configured in the NoSQL database' (out of scope to reword)") {
        val r = PipelineAPIController.pipelineNotFound("rn_p")
        assert(r.getStatusCode.value == 404 && errorOf(r) == "Pipeline: rn_p is not configured in the NoSQL database", r.getBody)
    }
}
