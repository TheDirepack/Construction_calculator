# Local SAM 3 (ggml, Vulkan)

Powers the labeler's **Find similar (SAM 3)** button. Runs on this machine's GPU
through Vulkan (ggml), no PyTorch. Nothing from it is ever trusted as a label:
results come back as pending proposals.

## How it is used
1. Select one box of a device on the page.
2. Every **verified** box of the same class on the page is a positive example.
   Every **rejected** proposal of that class is a negative example.
3. Click **Find similar (SAM 3)**. Each 1008 px tile of the page gets the example
   crops pasted in a strip along the bottom, SAM 3 is prompted with those boxes,
   and matches inside the page area become pending boxes of that class.
   Matches whose size is far from the examples are dropped.

## Setup (already done on this laptop under `~/sam3_local`)
```bash
python3 -m venv ~/sam3_local/venv && ~/sam3_local/venv/bin/pip install cmake ninja
git clone https://github.com/ropoctl/sam3cpp ~/sam3_local/src/sam3cpp
git clone --depth 1 --branch v1.4.321 https://github.com/KhronosGroup/Vulkan-Headers ~/sam3_local/src/vkh
# apply sam3_local/sam3cpp-exemplars.patch (adds predict_exemplars + sam3-worker + Vulkan switch)
cd ~/sam3_local/src/sam3cpp && git apply <repo>/ml/symbol-detector/sam3_local/sam3cpp-exemplars.patch
cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release -DSAM3CPP_ENABLE_VULKAN=ON \
  -DCMAKE_CXX_FLAGS=-I$HOME/sam3_local/src/vkh/include -DCMAKE_C_FLAGS=-I$HOME/sam3_local/src/vkh/include \
  -DVulkan_INCLUDE_DIR=$HOME/sam3_local/src/vkh/include
cmake --build build --target sam3-worker
for f in sam3-image-q8_0.gguf sam3-image-q8_0.gguf.tensor_map.json; do curl -L -o ~/sam3_local/models/$f \
  https://huggingface.co/rob-laz/sam3-gguf/resolve/main/$f; done   # the loader needs the tensor map beside the weights
```
Env overrides: `BPS_SAM3_ROOT`, `BPS_SAM3_WORKER`, `BPS_SAM3_MODEL`, `BPS_SAM3_CPU=1`.

## How matches are made trustworthy
SAM 3 is trained on photos and, on thin-line CAD symbols, usually answers with one *part* of the
symbol (the circle in a troffer). `find_similar` therefore treats its output as proposals: it learns
where that part sits inside each of your exemplars, grows every same-sized part detection to a whole
symbol, and keeps it only if the pixels match your exemplars (normalised cross-correlation >= 0.70).
Blank tiles are skipped. The q8_0 weights are used by default: same speed as f16 on the iGPU (about
45 s per 1008 px tile) and no device losses in testing.
