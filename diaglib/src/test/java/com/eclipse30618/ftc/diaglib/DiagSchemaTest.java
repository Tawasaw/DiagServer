package com.eclipse30618.ftc.diaglib;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class DiagSchemaTest {
    private DiagSchema parse(String json) { return DiagSchema.fromConfig(null, json); }

    @Test public void resolvesForwardReferencesAndLoggingFields() {
        DiagSchema s = parse("{groups:{heading:{fields:{yaw:{ref:true}}},imu:{fields:{yaw:{unit:'deg'}}},metadata:{graph:false,fields:{run_id:{type:'long'}}}}}");
        assertEquals(2, s.getFields().size());
        assertEquals("run_id", s.getFields().get(0).name);
        assertEquals("long", s.getFields().get(0).type);
        assertEquals("double", s.getFields().get(1).type);
        assertEquals("deg", s.getFields().get(1).unit);
        FieldCatalog catalog = new FieldCatalog();
        for (SchemaField f : s.getFields()) catalog.add(f.name, f.type, f.unit);
        DiagSnapshotBuilder builder = new DiagSnapshotBuilder(2);
        builder.set(s.indexOf("run_id"), "123");
        builder.set(s.indexOf("yaw"), "45");
        assertEquals("45,123", builder.build().toCsv(new int[] {catalog.indexOf("yaw"), catalog.indexOf("run_id")}));
    }

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private DiagSchema parseFile(String name, String content) throws Exception {
        Path file = temp.newFile(name).toPath();
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return DiagSchema.fromConfig(null, file.toString());
    }

    @Test public void yamlAndJsonFilesHaveTheSameFieldsAndSettings() throws Exception {
        DiagSchema yaml = parseFile("schema.yaml",
                "port: 5601\nstrict: true\nmax_rate_hz: 20\n"
                + "groups:\n  imu:\n    title: IMU\n    fields:\n      yaw: {unit: deg}\n");
        DiagSchema json = parseFile("schema.json",
                "{port:5601,strict:true,max_rate_hz:20,"
                + "groups:{imu:{title:'IMU',fields:{yaw:{unit:'deg'}}}}}");

        assertEquals(json.getPort(), yaml.getPort());
        assertEquals(json.isStrict(), yaml.isStrict());
        assertEquals(json.getMaxRateHz(), yaml.getMaxRateHz());
        assertEquals(json.getFields().get(0).name, yaml.getFields().get(0).name);
        assertEquals(json.getFields().get(0).type, yaml.getFields().get(0).type);
        assertEquals(json.getFields().get(0).unit, yaml.getFields().get(0).unit);
        assertEquals(json.getGraphs().toString(), yaml.getGraphs().toString());
    }

    @Test public void yamlPreservesGraphAndSeriesOrderWithForwardReferences() throws Exception {
        DiagSchema schema = parseFile("schema.yml",
                "groups:\n"
                + "  z-heading:\n    fields:\n      yaw: {ref: true}\n      alpha: {}\n"
                + "  a-imu:\n    fields:\n      yaw: {unit: deg}\n"
                + "  metadata:\n    graph: false\n    fields:\n      run_id: {type: long}\n");

        assertEquals(3, schema.getFields().size());
        assertEquals(2, schema.getGraphs().length());
        assertEquals("z-heading", schema.getGraphs().getJSONObject(0).getString("id"));
        assertEquals("a-imu", schema.getGraphs().getJSONObject(1).getString("id"));
        assertEquals("[\"yaw\",\"alpha\"]",
                schema.getGraphs().getJSONObject(0).getJSONArray("series").toString());
    }

    @Test public void rejectsMalformedYamlAndDuplicateKeysWithFileContext() throws Exception {
        String[] invalid = {"groups: [", "groups: {}\ngroups: {}\n"};
        for (int i = 0; i < invalid.length; i++) {
            String name = "invalid-" + i + ".yaml";
            String content = invalid[i];
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> parseFile(name, content));
            assertTrue(error.getMessage(), error.getMessage().contains("Invalid schema YAML file"));
            assertTrue(error.getMessage(), error.getMessage().contains(name));
        }
    }

    @Test public void rejectsInvalidSchemas() {
        String[] invalid = {
            "{fields:[]}", "{graphs:[]}", "{subscribe:[]}", "{version:2}",
            "{groups:{g:{fields:{x:{ref:true}}}}}",
            "{groups:{g:{fields:{x:{}}},h:{fields:{x:{}}}}}",
            "{groups:{g:{fields:{x:{type:'float'}}}}}",
            "{groups:{g:{fields:{x:{ref:true,unit:'deg'}}}}}",
            "{groups:{g:{graph:'false',fields:{x:{}}}}}"
        };
        for (String json : invalid) {
            try { parse(json); fail("Accepted: " + json); }
            catch (IllegalArgumentException expected) { }
        }
    }
}
