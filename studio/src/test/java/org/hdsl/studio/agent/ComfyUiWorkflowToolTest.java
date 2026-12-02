package org.hdsl.studio.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.hdsl.studio.Identity;
import org.hdsl.studio.crypto.KeyVault;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.provider.ProviderKeys;
import org.hdsl.studio.provider.comfyui.ComfyUiProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** comfyui_workflow：object_info 过滤、提交校验、提交后轮询 history。 */
class ComfyUiWorkflowToolTest {

    @TempDir
    Path dir;

    Db db;
    ProviderKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        db = new Db(dir.resolve("studio.db"));
        keys = new ProviderKeys(db, new KeyVault(dir));
        keys.add("comfyui", "local", "http://127.0.0.1:8188", null);
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    private Tool.ToolContext ctx() {
        return new Tool.ToolContext(new Identity("u1", "admin"), null);
    }

    private static JsonObject info() {
        return JsonParser.parseString("""
                {
                  "KSampler": {
                    "input": {"required": {
                      "model": ["MODEL"],
                      "seed": ["INT", {"default": 0, "min": 0}],
                      "steps": ["INT", {"default": 20}],
                      "cfg": ["FLOAT", {"default": 7.0}],
                      "sampler_name": [["euler", "dpmpp_2m"], {"default": "euler"}],
                      "scheduler": [["normal", "karras"], {"default": "normal"}],
                      "positive": ["CONDITIONING"],
                      "negative": ["CONDITIONING"],
                      "latent_image": ["LATENT"],
                      "denoise": ["FLOAT", {"default": 1.0}]
                    }},
                    "output": ["LATENT"],
                    "category": "sampling"
                  },
                  "CheckpointLoaderSimple": {
                    "input": {"required": {"ckpt_name": [
                      ["v1-5-pruned-emaonly.safetensors", "sd_xl_base_1.0.safetensors"],
                      {"default": "v1-5-pruned-emaonly.safetensors"}]}},
                    "output": ["MODEL", "CLIP", "VAE"],
                    "category": "loaders"
                  },
                  "EmptyLatentImage": {
                    "input": {"required": {
                      "width": ["INT", {"default": 512}],
                      "height": ["INT", {"default": 512}],
                      "batch_size": ["INT", {"default": 1}]}},
                    "output": ["LATENT"],
                    "category": "latent"
                  },
                  "CLIPTextEncode": {
                    "input": {"required": {
                      "text": ["STRING", {"multiline": true}],
                      "clip": ["CLIP"]}},
                    "output": ["CONDITIONING"],
                    "category": "conditioning"
                  },
                  "VAEDecode": {
                    "input": {"required": {"samples": ["LATENT"], "vae": ["VAE"]}},
                    "output": ["IMAGE"],
                    "category": "latent"
                  },
                  "SaveImage": {
                    "input": {"required": {
                      "images": ["IMAGE"],
                      "filename_prefix": ["STRING", {"default": "ComfyUI"}]}},
                    "output": [],
                    "output_node": true,
                    "category": "image"
                  }
                }
                """).getAsJsonObject();
    }

    private static String text2imgApi() {
        return """
                {
                  "3": {"class_type": "KSampler", "inputs": {
                    "seed": 1, "steps": 20, "cfg": 7, "sampler_name": "euler",
                    "scheduler": "normal", "denoise": 1, "model": ["4", 0],
                    "positive": ["6", 0], "negative": ["7", 0], "latent_image": ["5", 0]}},
                  "4": {"class_type": "CheckpointLoaderSimple",
                        "inputs": {"ckpt_name": "v1-5-pruned-emaonly.safetensors"}},
                  "5": {"class_type": "EmptyLatentImage",
                        "inputs": {"width": 512, "height": 512, "batch_size": 1}},
                  "6": {"class_type": "CLIPTextEncode",
                        "inputs": {"text": "cat", "clip": ["4", 1]}},
                  "7": {"class_type": "CLIPTextEncode",
                        "inputs": {"text": "bad", "clip": ["4", 1]}},
                  "8": {"class_type": "VAEDecode", "inputs": {"samples": ["3", 0], "vae": ["4", 2]}},
                  "9": {"class_type": "SaveImage", "inputs": {"filename_prefix": "hdsl", "images": ["8", 0]}}
                }
                """;
    }

    /** 录播 ComfyUI：记录提交体，第一次 history 返回空，第二次返回产物。 */
    private static final class Fake implements ComfyUiProvider.Transport {
        final JsonObject objectInfo;
        final JsonObject done;
        final List<String> urls = new ArrayList<>();
        final List<JsonObject> posts = new ArrayList<>();
        int historyCalls;

        Fake(JsonObject objectInfo, JsonObject done) {
            this.objectInfo = objectInfo;
            this.done = done;
        }

        @Override
        public JsonObject post(String url, JsonObject body) {
            urls.add(url);
            posts.add(body.deepCopy());
            return JsonParser.parseString("{\"prompt_id\":\"p-1\",\"number\":1}")
                    .getAsJsonObject();
        }

        @Override
        public JsonObject get(String url) {
            urls.add(url);
            if (url.endsWith("/object_info")) return objectInfo;
            if (url.contains("/history/p-1")) {
                historyCalls++;
                return historyCalls < 2 ? new JsonObject() : done;
            }
            throw new IllegalStateException("unexpected GET " + url);
        }

        @Override
        public byte[] download(String url) {
            return new byte[0];
        }
    }

    @Test
    void objectInfoCanBeFilteredAndReturnsModelChoices() throws Exception {
        ComfyUiWorkflowTool tool = new ComfyUiWorkflowTool(keys,
                new Fake(info(), new JsonObject()));

        JsonObject byNode = tool.execute(ctx(), JsonParser.parseString(
                "{\"action\":\"object_info\",\"nodes\":\"KSampler\"}").getAsJsonObject());
        assertEquals(1, byNode.get("count").getAsInt(), byNode.toString());
        JsonObject node = byNode.getAsJsonArray("nodes").get(0).getAsJsonObject();
        assertEquals("KSampler", node.get("name").getAsString(), node.toString());
        assertTrue(node.getAsJsonObject("inputs").getAsJsonObject("required")
                .has("seed"), node.toString());
        assertEquals(0, byNode.getAsJsonArray("models").size(), byNode.toString());

        JsonObject byModel = tool.execute(ctx(), JsonParser.parseString(
                "{\"action\":\"object_info\",\"nodes\":\"Checkpoint\"}").getAsJsonObject());
        JsonArray models = byModel.getAsJsonArray("models");
        assertEquals(1, models.size(), byModel.toString());
        JsonObject model = models.get(0).getAsJsonObject();
        assertEquals("CheckpointLoaderSimple", model.get("node").getAsString(), model.toString());
        assertEquals("ckpt_name", model.get("input").getAsString(), model.toString());
        assertEquals("v1-5-pruned-emaonly.safetensors",
                model.getAsJsonArray("choices").get(0).getAsString(), model.toString());
    }

    @Test
    void submitPollsHistoryAndParsesOutputs() throws Exception {
        JsonObject history = JsonParser.parseString("""
                {"p-1":{
                  "outputs":{"9":{"images":[
                    {"filename":"a.png","subfolder":"","type":"output"}]}},
                  "status":{"status_str":"success","completed":true}
                }}
                """).getAsJsonObject();
        Fake fake = new Fake(info(), history);
        ComfyUiWorkflowTool tool = new ComfyUiWorkflowTool(keys, fake, 1, 5_000);

        JsonObject result = tool.execute(ctx(), JsonParser.parseString(
                        "{\"action\":\"submit\",\"workflow\":" + text2imgApi() + "}")
                .getAsJsonObject());

        assertEquals("done", result.get("status").getAsString(), result.toString());
        assertEquals("p-1", result.get("promptId").getAsString(), result.toString());
        assertEquals(1, result.get("count").getAsInt(), result.toString());
        JsonObject output = result.getAsJsonArray("outputs").get(0).getAsJsonObject();
        assertEquals("a.png", output.get("filename").getAsString(), output.toString());
        assertTrue(output.get("url").getAsString().contains("/view?filename=a.png"),
                output.toString());

        assertEquals(1, fake.posts.size(), fake.urls.toString());
        assertTrue(fake.urls.contains("http://127.0.0.1:8188/prompt"),
                fake.urls.toString());
        JsonObject prompt = fake.posts.get(0).getAsJsonObject("prompt");
        assertTrue(prompt.has("3"), prompt.toString());
        assertEquals("KSampler",
                prompt.getAsJsonObject("3").get("class_type").getAsString(), prompt.toString());
        assertTrue(fake.historyCalls >= 2, "history 轮询至少两次");
    }

    @Test
    void submitRejectsMissingNodeAndBrokenLink() throws Exception {
        ComfyUiWorkflowTool tool = new ComfyUiWorkflowTool(keys,
                new Fake(info(), new JsonObject()), 1, 5_000);

        JsonObject missing = tool.execute(ctx(), JsonParser.parseString("""
                {"action":"submit","workflow":{"1":{"class_type":"NotARealNode","inputs":{}}}}
                """).getAsJsonObject());
        assertEquals("invalid_params", missing.get("error").getAsString(), missing.toString());
        assertTrue(missing.get("message").getAsString().contains("NotARealNode"),
                missing.toString());

        JsonObject broken = tool.execute(ctx(), JsonParser.parseString("""
                {"action":"submit","workflow":
                  {"3":{"class_type":"KSampler","inputs":{
                    "seed":1,"steps":20,"cfg":7,"sampler_name":"euler","scheduler":"normal",
                    "denoise":1,"model":["99",0],"positive":["6",0],"negative":["7",0],
                    "latent_image":["5",0]}},
                   "6":{"class_type":"CLIPTextEncode","inputs":{"text":"cat","clip":["4",1]}},
                   "7":{"class_type":"CLIPTextEncode","inputs":{"text":"bad","clip":["4",1]}},
                   "5":{"class_type":"EmptyLatentImage",
                        "inputs":{"width":512,"height":512,"batch_size":1}},
                   "4":{"class_type":"CheckpointLoaderSimple",
                        "inputs":{"ckpt_name":"v1-5-pruned-emaonly.safetensors"}}}}
                """).getAsJsonObject());
        assertEquals("invalid_params", broken.get("error").getAsString(), broken.toString());
        assertTrue(broken.get("message").getAsString().contains("断链"), broken.toString());
    }
}
