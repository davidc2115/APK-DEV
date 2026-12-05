"""
JARVIS : animation d'une image en clip vidéo (LTX-Video 0.9.8 13B distillé, Lightricks) sur Modal.

Déployé sur chaque compte Modal par l'action GitHub « Déployer Modal » (.github/workflows/modal.yml).
Adresse : https://<espace>--jarvis-video.modal.run — protégée par les jetons d'accès Modal (Modal-Key / Modal-Secret).

Entrée (POST JSON) : {"image": JPEG en base64, "prompt": consigne anglaise, "secondes": 2 à 5, "vertical": true/false}
Sortie : la vidéo MP4 (24 images/s).
"""
import modal

MODELE = "Lightricks/LTX-Video-0.9.8-13B-distilled"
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
    """Télécharge le modèle une fois dans le volume (lancé par l'action GitHub après le déploiement)."""
    from huggingface_hub import snapshot_download

    snapshot_download(MODELE)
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
