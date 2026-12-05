"""
JARVIS : animation d'une image en clip vidéo (LTX-Video 0.9.8 13B distillé, Lightricks) sur Modal.

Déployé sur chaque compte Modal par l'action GitHub « Déployer Modal » (.github/workflows/modal.yml).
Adresse : https://<espace>--jarvis-video.modal.run — protégée par les jetons d'accès Modal (Modal-Key / Modal-Secret).

Entrée (POST JSON) : {"image": JPEG en base64, "prompt": consigne anglaise, "secondes": 2 à 5, "vertical": true/false}
Sortie : la vidéo MP4 (24 images/s).
"""
import modal

MODELE = "Lightricks/LTX-Video-0.9.8-13B-distilled"
# Retouche d'une vidéo (même modèle que le Space Hugging Face de JoyAI, quand son quota gratuit est épuisé).
JOYAI = "jdopensource/JoyAI-Video-Edit-Diffusers"
MIMO = "XiaomiMiMo/MiMo-VL-7B-RL-2508"
NEG = "worst quality, inconsistent motion, blurry, jittery, distorted, deformed face, extra limbs, text, watermark"

app = modal.App("jarvis-video")
modeles = modal.Volume.from_name("jarvis-video-modeles", create_if_missing=True)
image = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("ffmpeg")
    .pip_install(
        "torch>=2.6",
        "diffusers==0.43.0",
        "transformers>=4.51",
        "accelerate",
        "sentencepiece",
        "protobuf",
        "imageio",
        "imageio-ffmpeg",
        "pillow",
        "fastapi[standard]",
        "huggingface_hub[hf_transfer]",
    )
    .env({"HF_HOME": "/modeles", "HF_HUB_ENABLE_HF_TRANSFER": "1"})
)


@app.function(image=modal.Image.debian_slim(python_version="3.11").pip_install("fastapi[standard]"), timeout=30)
@modal.fastapi_endpoint(method="GET", label="jarvis-video-etat", requires_proxy_auth=True)
def etat():
    """Point de contrôle léger (sans GPU) : JARVIS vérifie que l'appli est déployée et que son jeton est accepté."""
    return {"ok": True, "appli": "jarvis-video", "modele": MODELE}


@app.function(image=image, volumes={"/modeles": modeles}, timeout=3600)
def prechargement():
    """Télécharge les modèles une fois dans le volume (lancé par l'action GitHub après le déploiement)."""
    from huggingface_hub import snapshot_download

    for depot in (MODELE, JOYAI, MIMO):
        snapshot_download(depot)
        modeles.commit()


@app.cls(image=image, gpu=["L40S", "A100-80GB"], volumes={"/modeles": modeles}, scaledown_window=240, timeout=1200, max_containers=1)
class Animateur:
    @modal.enter()
    def charger(self):
        import torch
        from diffusers import LTXConditionPipeline

        self.pipe = LTXConditionPipeline.from_pretrained(MODELE, torch_dtype=torch.bfloat16).to("cuda")
        self.pipe.vae.enable_tiling()

    @modal.fastapi_endpoint(method="POST", label="jarvis-video", requires_proxy_auth=True)
    def animer(self, demande: dict):
        import base64
        import io
        import os
        import tempfile

        import torch
        from diffusers.pipelines.ltx.pipeline_ltx_condition import LTXVideoCondition
        from diffusers.utils import export_to_video
        from fastapi import HTTPException, Response
        from PIL import Image

        try:
            img = Image.open(io.BytesIO(base64.b64decode(demande["image"]))).convert("RGB")
        except Exception as e:
            raise HTTPException(status_code=400, detail=f"image illisible : {e}")
        prompt = str(demande.get("prompt", ""))[:1500] or "subtle natural motion, cinematic"
        secondes = max(2, min(5, int(demande.get("secondes", 4))))
        vertical = bool(demande.get("vertical", True))
        largeur, hauteur = (576, 1024) if vertical else (1024, 576)
        # Recadrage au format, sans déformer.
        r = largeur / hauteur
        w0, h0 = img.size
        if w0 / h0 > r:
            nw = int(h0 * r)
            img = img.crop(((w0 - nw) // 2, 0, (w0 - nw) // 2 + nw, h0))
        else:
            nh = int(w0 / r)
            img = img.crop((0, (h0 - nh) // 2, w0, (h0 - nh) // 2 + nh))
        img = img.resize((largeur, hauteur))
        images = (secondes * 24 // 8) * 8 + 1
        commun = dict(
            conditions=[LTXVideoCondition(image=img, frame_index=0)],
            prompt=prompt,
            negative_prompt=NEG,
            width=largeur,
            height=hauteur,
            num_frames=images,
            guidance_scale=1.0,
            decode_timestep=0.05,
            decode_noise_scale=0.025,
            image_cond_noise_scale=0.0,
            generator=torch.Generator().manual_seed(int.from_bytes(os.urandom(4), "little")),
        )
        try:
            # Pas de temps du modèle distillé (documentation de diffusers).
            frames = self.pipe(timesteps=[1000, 993, 987, 981, 975, 909, 725, 0.03], **commun).frames[0]
        except Exception:
            frames = self.pipe(num_inference_steps=8, **commun).frames[0]
        with tempfile.NamedTemporaryFile(suffix=".mp4", delete=False) as f:
            chemin = f.name
        export_to_video(frames, chemin, fps=24)
        with open(chemin, "rb") as f:
            octets = f.read()
        os.remove(chemin)
        return Response(content=octets, media_type="video/mp4")


# ---------------------------------------------------------------------------------------------------------------------
# RETOUCHE (JoyAI-Video-Edit) : un morceau de vidéo (≈ 4 s) réécrit selon la consigne, mêmes gestes et même cadrage.
# Adresse : https://<espace>--jarvis-retouche.modal.run (mêmes jetons d'accès que l'animation).
# Entrée (POST JSON) : {"video": MP4 en base64, "consigne": texte, "secondes": durée, "graine": entier, "reference": JPEG en base64 ou null}
# Sortie : la vidéo MP4 retouchée (16 images/s).

image_retouche = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("git", "ffmpeg")
    .pip_install(
        "torch>=2.6",
        "torchvision",
        "transformers>=4.51,<5",
        "accelerate",
        "safetensors",
        "sentencepiece",
        "imageio",
        "imageio-ffmpeg",
        "pillow",
        "fastapi[standard]",
        "huggingface_hub[hf_transfer]",
    )
    .pip_install("git+https://github.com/feice-huang/diffusers.git@add_joyvideoedit")
    .env({"HF_HOME": "/modeles", "HF_HUB_ENABLE_HF_TRANSFER": "1"})
)


@app.cls(image=image_retouche, gpu=["A100-80GB", "H100"], volumes={"/modeles": modeles}, scaledown_window=300, timeout=1800, max_containers=1)
class Retoucheur:
    @modal.enter()
    def charger(self):
        import torch
        from diffusers import JoyVideoEditPipeline
        from transformers import AutoProcessor, Qwen2_5_VLForConditionalGeneration

        processeur = AutoProcessor.from_pretrained(MIMO)
        encodeur = Qwen2_5_VLForConditionalGeneration.from_pretrained(MIMO, torch_dtype=torch.bfloat16)
        self.pipe = JoyVideoEditPipeline.from_pretrained(JOYAI, text_encoder=encodeur, processor=processeur, torch_dtype=torch.bfloat16).to("cuda")

    @modal.fastapi_endpoint(method="POST", label="jarvis-retouche", requires_proxy_auth=True)
    def retoucher(self, demande: dict):
        import base64
        import io
        import os
        import tempfile

        import imageio
        import torch
        from diffusers.utils import export_to_video
        from fastapi import HTTPException, Response
        from PIL import Image

        consigne = str(demande.get("consigne", "")).strip()[:1500]
        if not consigne:
            raise HTTPException(status_code=400, detail="consigne vide")
        with tempfile.NamedTemporaryFile(suffix=".mp4", delete=False) as f:
            f.write(base64.b64decode(demande["video"]))
            source = f.name
        try:
            lecteur = imageio.get_reader(source, "ffmpeg")
            ips = float(lecteur.get_meta_data().get("fps") or 24.0)
            images = [Image.fromarray(x).convert("RGB") for x in lecteur]
            lecteur.close()
        except Exception as e:
            raise HTTPException(status_code=400, detail=f"vidéo illisible : {e}")
        finally:
            os.remove(source)
        if not images:
            raise HTTPException(status_code=400, detail="vidéo vide")
        # 16 images/s, 8n + 1 images, côtés multiples de 24 (832 px au plus) : le format du modèle.
        secondes = min(float(demande.get("secondes", len(images) / ips)), len(images) / ips)
        n = max(9, ((int(secondes * 16) - 1) // 8) * 8 + 1)
        suite = [images[min(len(images) - 1, round(j * ips / 16))] for j in range(n)]
        w0, h0 = suite[0].size
        k = min(1.0, 832 / max(w0, h0))
        largeur, hauteur = max(24, round(w0 * k / 24) * 24), max(24, round(h0 * k / 24) * 24)
        suite = [im.resize((largeur, hauteur)) for im in suite]
        options = dict(video=suite, prompt=consigne, num_inference_steps=2, output_type="pil",
                       generator=torch.Generator(device="cuda").manual_seed(int(demande.get("graine", 0)) & 0x7FFFFFFF))
        if demande.get("reference"):
            try:
                options["ref_image"] = Image.open(io.BytesIO(base64.b64decode(demande["reference"]))).convert("RGB")
            except Exception:
                pass
        try:
            images_sortie = self.pipe(height=hauteur, width=largeur, **options).frames[0]
        except TypeError:
            images_sortie = self.pipe(**options).frames[0]
        with tempfile.NamedTemporaryFile(suffix=".mp4", delete=False) as f:
            chemin = f.name
        export_to_video(images_sortie, chemin, fps=16)
        with open(chemin, "rb") as f:
            octets = f.read()
        os.remove(chemin)
        return Response(content=octets, media_type="video/mp4")
