package org.hdsl.studio.provider.comfyui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

/** ComfyUI 工作流校验：缺节点、断链、缺必填输入、UI 格式转换。 */
class ComfyWorkflowTest {

    static JsonObject info() {
        return JsonParser.parseString("""
                {
                  "KSampler": {
                    "input": {"required": {
                      "model": ["MODEL"],
                      "seed": ["INT", {"default": 0, "min": 0, "max": 18446744073709551615}],
                      "steps": ["INT", {"default": 20, "min": 1, "max": 10000}],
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

    static String text2imgApi() {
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

    @Test
    void apiWorkflowPassesAndKeepsTheGraph() throws Exception {
        JsonObject prompt = ComfyWorkflow.toApiPrompt(
                JsonParser.parseString(text2imgApi()), info());
        assertEquals(7, prompt.size(), prompt.toString());
        assertEquals("KSampler", prompt.getAsJsonObject("3").get("class_type").getAsString());
    }

    @Test
    void missingNodeTypeIsReported() {
        JsonObject workflow = JsonParser.parseString("""
                {"1": {"class_type": "NotARealNode", "inputs": {}}}
                """).getAsJsonObject();
        var error = assertThrows(ComfyWorkflow.Invalid.class,
                () -> ComfyWorkflow.toApiPrompt(workflow, info()));
        assertTrue(error.getMessage().contains("NotARealNode"), error.getMessage());
        assertTrue(error.getMessage().contains("object_info"), error.getMessage());
    }

    @Test
    void brokenLinkIsReported() {
        JsonObject workflow = JsonParser.parseString("""
                {"3": {"class_type": "KSampler", "inputs": {
                  "seed": 1, "steps": 20, "cfg": 7, "sampler_name": "euler",
                  "scheduler": "normal", "denoise": 1, "model": ["99", 0],
                  "positive": ["6", 0], "negative": ["7", 0], "latent_image": ["5", 0]}},
                 "6": {"class_type": "CLIPTextEncode", "inputs": {"text": "cat", "clip": ["4", 1]}},
                 "7": {"class_type": "CLIPTextEncode", "inputs": {"text": "bad", "clip": ["4", 1]}},
                 "5": {"class_type": "EmptyLatentImage",
                       "inputs": {"width": 512, "height": 512, "batch_size": 1}},
                 "4": {"class_type": "CheckpointLoaderSimple",
                       "inputs": {"ckpt_name": "v1-5-pruned-emaonly.safetensors"}}}
                """).getAsJsonObject();
        var error = assertThrows(ComfyWorkflow.Invalid.class,
                () -> ComfyWorkflow.toApiPrompt(workflow, info()));
        assertTrue(error.getMessage().contains("断链"), error.getMessage());
        assertTrue(error.getMessage().contains("99"), error.getMessage());
    }

    @Test
    void missingRequiredInputIsReported() {
        JsonObject workflow = JsonParser.parseString("""
                {"4": {"class_type": "CheckpointLoaderSimple", "inputs": {}}}
                """).getAsJsonObject();
        var error = assertThrows(ComfyWorkflow.Invalid.class,
                () -> ComfyWorkflow.toApiPrompt(workflow, info()));
        assertTrue(error.getMessage().contains("ckpt_name"), error.getMessage());
    }

    @Test
    void uiWorkflowIsConvertedWithWidgetNamesAndSeedControl() throws Exception {
        JsonObject ui = JsonParser.parseString("""
                {
                  "nodes": [
                    {"id": 4, "type": "CheckpointLoaderSimple", "inputs": [],
                     "widgets_values": ["v1-5-pruned-emaonly.safetensors"]},
                    {"id": 5, "type": "EmptyLatentImage", "inputs": [],
                     "widgets_values": [512, 512, 1]},
                    {"id": 6, "type": "CLIPTextEncode",
                     "inputs": [{"name": "clip", "type": "CLIP", "link": 2}],
                     "widgets_values": ["cat"]},
                    {"id": 7, "type": "CLIPTextEncode",
                     "inputs": [{"name": "clip", "type": "CLIP", "link": 3}],
                     "widgets_values": ["bad"]},
                    {"id": 3, "type": "KSampler",
                     "inputs": [
                       {"name": "model", "type": "MODEL", "link": 1},
                       {"name": "positive", "type": "CONDITIONING", "link": 4},
                       {"name": "negative", "type": "CONDITIONING", "link": 5},
                       {"name": "latent_image", "type": "LATENT", "link": 6},
                       {"name": "seed", "type": "INT", "widget": {"name": "seed"}, "link": null},
                       {"name": "steps", "type": "INT", "widget": {"name": "steps"}, "link": null},
                       {"name": "cfg", "type": "FLOAT", "widget": {"name": "cfg"}, "link": null},
                       {"name": "sampler_name", "type": "COMBO",
                        "widget": {"name": "sampler_name"}, "link": null},
                       {"name": "scheduler", "type": "COMBO",
                        "widget": {"name": "scheduler"}, "link": null},
                       {"name": "denoise", "type": "FLOAT", "widget": {"name": "denoise"}, "link": null}
                     ],
                     "widgets_values": [42, "randomize", 20, 7, "euler", "normal", 1]},
                    {"id": 8, "type": "VAEDecode",
                     "inputs": [{"name": "samples", "type": "LATENT", "link": 7},
                                {"name": "vae", "type": "VAE", "link": 8}]},
                    {"id": 9, "type": "SaveImage",
                     "inputs": [{"name": "images", "type": "IMAGE", "link": 9}],
                     "widgets_values": ["hdsl"]}
                  ],
                  "links": [
                    [1, 4, 0, 3, 0, "MODEL"],
                    [2, 4, 1, 6, 0, "CLIP"],
                    [3, 4, 1, 7, 0, "CLIP"],
                    [4, 6, 0, 3, 1, "CONDITIONING"],
                    [5, 7, 0, 3, 2, "CONDITIONING"],
                    [6, 5, 0, 3, 3, "LATENT"],
                    [7, 3, 0, 8, 0, "LATENT"],
                    [8, 4, 2, 8, 1, "VAE"],
                    [9, 8, 0, 9, 0, "IMAGE"]
                  ]
                }
                """).getAsJsonObject();

        JsonObject prompt = ComfyWorkflow.toApiPrompt(ui, info());
        JsonObject sampler = prompt.getAsJsonObject("3").getAsJsonObject("inputs");
        assertEquals(42, sampler.get("seed").getAsInt(), sampler.toString());
        assertEquals(20, sampler.get("steps").getAsInt(), sampler.toString());
        assertEquals(7, sampler.get("cfg").getAsInt(), sampler.toString());
        assertEquals("euler", sampler.get("sampler_name").getAsString(), sampler.toString());
        assertEquals("normal", sampler.get("scheduler").getAsString(), sampler.toString());
        assertEquals(1, sampler.get("denoise").getAsInt(), sampler.toString());
        assertEquals("4", sampler.getAsJsonArray("model").get(0).getAsString(), sampler.toString());
        assertEquals(0, sampler.getAsJsonArray("model").get(1).getAsInt(), sampler.toString());
        assertEquals("hdsl", prompt.getAsJsonObject("9").getAsJsonObject("inputs")
                .get("filename_prefix").getAsString(), prompt.toString());
    }
}
