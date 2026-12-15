#!/usr/bin/env python3
"""Turn one CoreAnimation GLSL ES 3.00 shader into GLSL that glslang can compile
to Vulkan SPIR-V. Loose uniforms become one block. Samplers stay separate.
framebuffer-fetch `inout` is written as `out` until the host has an input attachment.
"""
import re
import sys


def names_of(names):
    out = []
    for name in names.split(","):
        name = re.sub(r"\[.*\]", "", name).strip()
        if name:
            out.append(name)
    return out


# The same block and the same locations in every shader, so a vertex stage and a
# fragment stage linked as one pipeline actually match.
ATTRIB = {
    "vertex_position": 0,
    "vertex_color": 1,
    "vertex_texcoord0": 2,
    "vertex_texcoord1": 3,
    "vertex_normal": 4,
    "vertex_texcoord2": 5,
}
VARYING = {
    "color": 0,
    "texcoord0_0": 1,
    "texcoord1_0": 2,
    "texcoordD": 3,
    "texcoordN": 4,
    "texcoord0": 5,
    "texcoord1": 6,
    "texcoord2": 7,
    "texcoord3": 8,
    "texcoord4": 9,
    "texcoord5": 10,
    "texcoord6": 11,
    "texcoord7": 12,
    "texcoord8": 13,
    "texcoord9": 14,
    "texcoord10": 15,
    "texcoord11": 16,
    "texcoord12": 17,
    "texcoord13": 18,
    "texcoord": 19,
    "result": 20,
}
BLOCK = """precision highp float;
layout(set=0, binding=0) uniform HakiosBlock {
  mat4 vertex_matrix;
  vec4 texmat0;
  vec4 texmat1;
  vec4 texmat2;
  vec4 texmatD;
  vec4 texmatW;
  vec4 coord_arg;
  vec4 function_arg;
  vec4 weight_1;
  vec4 weight_2[2];
  vec4 colours[5];
  vec2 offset_4[4];
  vec2 offset_7[7];
  vec3 color_matrix_3[3];
  vec3 color_matrix_4[4];
  float divide;
  float noise_scale;
} hakios_block;
#define vertex_matrix hakios_block.vertex_matrix
#define texmat0 hakios_block.texmat0
#define texmat1 hakios_block.texmat1
#define texmat2 hakios_block.texmat2
#define texmatD hakios_block.texmatD
#define texmatW hakios_block.texmatW
#define coord_arg hakios_block.coord_arg
#define function_arg hakios_block.function_arg
#define divide hakios_block.divide
#define noise_scale hakios_block.noise_scale
#define colours hakios_block.colours
"""

# Declaration "weight[2]" is a different member from plain "weight".
UNIFORM_MEMBER = {
    ("weight", 2): "weight_2",
    ("weight", 1): "weight_1",
    ("offset", 4): "offset_4",
    ("offset", 7): "offset_7",
    ("color_matrix", 3): "color_matrix_3",
    ("color_matrix", 4): "color_matrix_4",
}


def locate(line):
    match = re.match(
        r"^(\s*)(attribute|varying|in|out)\s+((?:highp|mediump|lowp)\s+)?(\w+)\s+(.+);\s*$",
        line,
    )
    if match is None:
        return line
    kind, prec, typ, names = match.group(2), match.group(3) or "", match.group(4), match.group(5)
    out = []
    for name in [part.strip() for part in names.split(",") if part.strip()]:
        base = re.sub(r"\[.*\]", "", name).strip()
        if kind == "attribute" or base in ATTRIB:
            loc = ATTRIB.get(base)
        else:
            loc = VARYING.get(base)
        if loc is None:
            out.append(f"{kind} {prec}{typ} {name};\n")
        else:
            out.append(f"layout(location={loc}) {kind} {prec}{typ} {name};\n")
    return "".join(out)


def sampler_binding(name, index):
    match = re.fullmatch(r"texture(\d+)", name)
    if match:
        return 1 + int(match.group(1))
    return 1 + index


def to_vulkan(text):
    text = text.replace("#version 300 es", "#version 450")
    text = text.replace("#define lowp highp", "#define lowp")
    text = text.replace("#define mediump highp", "#define mediump\n#define highp")
    text = text.replace(" inout ", " out ")
    lines = []
    opaque = []
    plain = []
    for line in text.splitlines(True):
        if line.startswith("#extension"):
            continue
        match = re.match(r"\s*uniform\s+(?:(?:highp|mediump|lowp)\s+)?(.+);\s*$", line)
        if match:
            rest = match.group(1).strip()
            typ, _, names = rest.partition(" ")
            if "sampler" in typ or "image" in typ:
                opaque.append((typ, names))
            else:
                plain.append(names)
            continue
        lines.append(locate(line))
    body = "".join(lines)
    block = BLOCK
    known = {
        "vertex_matrix", "texmat0", "texmat1", "texmat2", "texmatD", "texmatW",
        "coord_arg", "function_arg", "divide", "noise_scale", "colours",
    }
    for names in plain:
        for part in [p.strip() for p in names.split(",") if p.strip()]:
            base = re.sub(r"\[.*\]", "", part).strip()
            found = re.search(r"\[(\d+)\]", part)
            count = int(found.group(1)) if found else 1
            member = UNIFORM_MEMBER.get((base, count))
            if member is None:
                if base in known:
                    continue
                continue
            block += f"#define {base} hakios_block.{member}\n"
    for index, (typ, names) in enumerate(opaque):
        for name in names_of(names):
            binding = sampler_binding(name, index)
            block += f"layout(set=0, binding={binding}) uniform {typ} {name};\n"
    return body.replace("#version 450\n", "#version 450\n" + block, 1)


def main():
    src, dst = sys.argv[1], sys.argv[2]
    with open(src, "r", encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    with open(dst, "w", encoding="utf-8") as handle:
        handle.write(to_vulkan(text))


if __name__ == "__main__":
    main()
