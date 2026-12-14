# Unreal Net Context Visualizer - Blueprint GAS policy extractor.
#
# Runs inside the Unreal Editor (commandlet):
#   UnrealEditor-Cmd.exe <Project.uproject> -run=pythonscript -script="<this file>" -EnablePlugins=PythonScriptPlugin ...
# Environment:
#   UNCV_OUT   output JSON path (required; written atomically, outside the project)
#   UNCV_PREV  previous output (optional; unchanged Blueprints are reused instead of loaded)
#
# Read-only: it loads Blueprint generated classes and reads their class default objects (CDO). It never saves,
# modifies or creates assets. The values are editor CDO defaults, not observations of a running game.
import json
import os
import time

import unreal

SCHEMA = 1
SOURCE = "editor-cdo-extraction"

POLICY_PROPS = [
    # (json key, native property name, valid values)
    ("netExecutionPolicy", "NetExecutionPolicy", ["LocalPredicted", "LocalOnly", "ServerInitiated", "ServerOnly"]),
    ("instancingPolicy", "InstancingPolicy", ["NonInstanced", "InstancedPerActor", "InstancedPerExecution"]),
    ("netSecurityPolicy", "NetSecurityPolicy", ["ClientOrServer", "ServerOnlyExecution", "ServerOnlyTermination", "ServerOnly"]),
    ("replicationPolicy", "ReplicationPolicy", ["ReplicateNo", "ReplicateYes"]),
]

errors = []


def log(msg):
    unreal.log("[UNCV] " + msg)


def snake(name):
    out = ""
    for i, ch in enumerate(name):
        if ch.isupper() and i > 0:
            out += "_"
        out += ch.lower()
    return out


def enum_to_name(value, valid):
    """Maps an unreal enum value to the C++ enumerator name (e.g. LOCAL_PREDICTED -> LocalPredicted)."""
    name = getattr(value, "name", None)
    if name is None:
        name = str(value).split(".")[-1].split(":")[0].strip("<> ")
    compact = name.replace("_", "").lower()
    for v in valid:
        if v.lower() == compact:
            return v
    try:
        idx = int(getattr(value, "value", value))
        if 0 <= idx < len(valid):
            return valid[idx]
    except Exception:
        pass
    return None


def read_policies(cdo, where):
    result = {}
    for key, prop, valid in POLICY_PROPS:
        value = None
        last_error = None
        for candidate in (prop, snake(prop)):
            try:
                value = cdo.get_editor_property(candidate)
                break
            except Exception as e:  # property name not resolvable under this spelling
                last_error = e
        if value is None:
            result[key] = None
            errors.append("%s: cannot read %s (%s)" % (where, prop, last_error))
        else:
            result[key] = enum_to_name(value, valid)
            if result[key] is None:
                errors.append("%s: unrecognized %s value %s" % (where, prop, value))
    return result


def quoted_path(tag_value):
    """`/Script/CoreUObject.Class'/Script/Mod.Name'` -> `/Script/Mod.Name`."""
    if not tag_value:
        return None
    s = str(tag_value)
    if "'" in s:
        parts = s.split("'")
        if len(parts) >= 2 and parts[1]:
            return parts[1]
    return s


def tag(asset_data, name):
    try:
        r = asset_data.get_tag_value(name)
    except Exception:
        try:
            r = unreal.AssetRegistryHelpers.get_tag_value(asset_data, name)
        except Exception:
            return None
    if isinstance(r, tuple):
        ok = r[0]
        return r[1] if ok and len(r) > 1 else None
    return r


def file_stamp(package_name):
    try:
        rel = unreal.PackageTools.package_name_to_filename(str(package_name), ".uasset")
        full = unreal.Paths.convert_relative_path_to_full(rel)
        st = os.stat(full)
        return {"file": full.replace("\\", "/"), "fileSize": st.st_size, "fileMtime": st.st_mtime_ns // 1000000}
    except Exception as e:
        errors.append("%s: no package file (%s)" % (package_name, e))
        return {"file": None, "fileSize": None, "fileMtime": None}


def cpp_name(class_path):
    # Every UGameplayAbility subclass is a UObject (not an AActor), so its C++ name has the `U` prefix.
    return "U" + class_path.split(".")[-1]


def top_level(path):
    pkg, name = path.rsplit(".", 1)
    return unreal.TopLevelAssetPath(pkg, name)


def main():
    out_path = os.environ.get("UNCV_OUT")
    if not out_path:
        raise RuntimeError("UNCV_OUT is not set")
    prev = {}
    prev_path = os.environ.get("UNCV_PREV")
    if prev_path and os.path.isfile(prev_path):
        try:
            with open(prev_path, "r", encoding="utf-8") as f:
                for a in json.load(f).get("abilities", []):
                    prev[a.get("generatedClass")] = a
        except Exception as e:
            errors.append("previous result ignored: %s" % e)

    started = time.time()
    registry = unreal.AssetRegistryHelpers.get_asset_registry()
    registry.search_all_assets(True)
    base = top_level("/Script/GameplayAbilities.GameplayAbility")

    # Native subclasses: their CDO values are the C++ constructor results (used to cross-check the static analysis).
    natives = {}
    try:
        derived = registry.get_derived_class_names([base], [])
    except Exception as e:
        derived = []
        errors.append("get_derived_class_names failed: %s" % e)
    native_paths = ["/Script/GameplayAbilities.GameplayAbility"]
    for p in derived:
        s = "%s.%s" % (p.package_name, p.asset_name) if hasattr(p, "package_name") else str(p)
        if s.startswith("/Script/"):
            native_paths.append(s)
    for path in sorted(set(native_paths)):
        try:
            cls = unreal.load_class(None, path)
            if cls is None:
                continue
            natives[path] = dict(cls=path, cppName=cpp_name(path), **read_policies(unreal.get_default_object(cls), path))
        except Exception as e:
            errors.append("%s: %s" % (path, e))

    # Blueprint subclasses (loaded or not), from asset registry class hierarchy tags.
    assets = unreal.AssetRegistryHelpers.get_derived_class_asset_data([base])
    project_dir = unreal.Paths.convert_relative_path_to_full(unreal.Paths.project_dir()).replace("\\", "/").rstrip("/") + "/"
    infos = {}
    for ad in assets:
        pkg = str(ad.package_name)
        name = str(ad.asset_name)
        gen = "%s.%s_C" % (pkg, name)
        stamp = file_stamp(pkg)
        infos[gen] = {
            "asset": "%s.%s" % (pkg, name),
            "generatedClass": gen,
            "parentClass": quoted_path(tag(ad, "ParentClass")),
            "nativeParentClass": quoted_path(tag(ad, "NativeParentClass")),
            "inProject": bool(stamp["file"]) and stamp["file"].lower().startswith(project_dir.lower()),
            **stamp,
        }

    def chain_of(gen):
        seen = []
        cur = gen
        while cur in infos and cur not in seen:
            seen.append(cur)
            cur = infos[cur]["parentClass"]
        return seen

    abilities = []
    reused = 0
    loaded = 0
    for gen in sorted(infos):
        info = infos[gen]
        chain = chain_of(gen)
        stamps = [[infos[c]["asset"], infos[c]["fileSize"], infos[c]["fileMtime"]] for c in chain]
        native = info["nativeParentClass"]
        native_values = {k: natives.get(native, {}).get(k) for k, _, _ in POLICY_PROPS}
        old = prev.get(gen)
        if old and old.get("chainStamps") == stamps and old.get("nativeParentValues") == native_values and None not in [s[2] for s in stamps]:
            abilities.append(old)
            reused += 1
            continue
        entry = dict(info)
        entry["chainStamps"] = stamps
        entry["nativeParentValues"] = native_values
        entry["blueprintParents"] = [infos[c]["asset"] for c in chain[1:]]
        try:
            cls = unreal.load_class(None, gen)
            if cls is None:
                raise RuntimeError("generated class not found")
            loaded += 1
            entry.update(read_policies(unreal.get_default_object(cls), gen))
            entry["loaded"] = True
        except Exception as e:
            entry["loaded"] = False
            for k, _, _ in POLICY_PROPS:
                entry[k] = None
            errors.append("%s: %s" % (gen, e))
        abilities.append(entry)

    # Parent policy (BP parent if any, else native parent) and whether this Blueprint overrides it.
    by_gen = {a["generatedClass"]: a for a in abilities}
    for a in abilities:
        parent = by_gen.get(a.get("parentClass")) or natives.get(a.get("parentClass")) or natives.get(a.get("nativeParentClass"))
        a["parentNetExecutionPolicy"] = parent.get("netExecutionPolicy") if parent else None
        a["overridesNetExecutionPolicy"] = (
            None if parent is None or a.get("netExecutionPolicy") is None or parent.get("netExecutionPolicy") is None
            else a["netExecutionPolicy"] != parent["netExecutionPolicy"]
        )

    result = {
        "schema": SCHEMA,
        "source": SOURCE,
        "note": "Class default object values read in the Unreal Editor. Not a runtime observation.",
        "engineVersion": unreal.SystemLibrary.get_engine_version(),
        "project": unreal.Paths.convert_relative_path_to_full(unreal.Paths.get_project_file_path()).replace("\\", "/"),
        "extractedAt": int(started * 1000),
        "durationMs": int((time.time() - started) * 1000),
        "stats": {"blueprints": len(abilities), "loaded": loaded, "reused": reused, "nativeClasses": len(natives)},
        "abilities": abilities,
        "nativeClasses": sorted(natives.values(), key=lambda n: n["cls"]),
        "errors": errors,
    }
    tmp = out_path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(result, f, indent=1, sort_keys=True)
    os.replace(tmp, out_path)
    log("wrote %d Blueprint abilities (%d loaded, %d reused) and %d native classes to %s" % (len(abilities), loaded, reused, len(natives), out_path))


main()
