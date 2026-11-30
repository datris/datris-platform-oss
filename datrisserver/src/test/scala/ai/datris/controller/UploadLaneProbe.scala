package ai.datris.controller

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.model.{Data, PipelineConfig}
import ai.datris.util.StatusUtil

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

/** Test-only door into the upload lane's ingest read for specs outside this
  * package: `StreamNotifier.stageData` (header off the payload,
  * `DataUtil.evolveSchema`, `CSVReader.readToWriter` into the staged file,
  * `Data.header`), with the schema write switched off so no config store is
  * needed, and the run's status lines going to `status`. Everything else runs exactly as in a run. */
object UploadLaneProbe {
    def stage(csv: String, config: PipelineConfig, status: StatusUtil): (Data, PipelineConfig) = {
        val bytes = csv.getBytes(StandardCharsets.UTF_8)
        new StreamNotifier(status).stageData(new ByteArrayInputStream(bytes), bytes.length.toLong, config, persistSchema = false)
    }
}
