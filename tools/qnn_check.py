"""Simplify the ONNX graph (fold dynamic-shape ops) and check QNN HTP placement in the x86 simulator."""
import collections, sys, time
import numpy as np, onnx, onnxruntime as ort, onnxruntime_qnn as oq

src, dst = sys.argv[1], sys.argv[2]
do_sim = "--nosim" not in sys.argv
m = onnx.load(src)
if "--skipsimplify" not in sys.argv:
    from onnxsim import simplify
    t = time.time(); m, ok = simplify(m); print(f"onnxsim ok={ok} in {time.time()-t:.1f}s")
    onnx.save(m, dst)
c = collections.Counter(n.op_type for n in m.graph.node)
print(len(m.graph.node), "nodes:", sorted(c.items(), key=lambda x: -x[1]))

x = np.load(sys.argv[3]); ref = np.load(sys.argv[4])
y = ort.InferenceSession(dst, providers=["CPUExecutionProvider"]).run(None, {"frame": x})[0]
print("simplified CPU rel err %.2e" % (np.abs(y - ref).sum() / np.abs(ref).sum()))
if not do_sim: sys.exit()

ort.register_execution_provider_library(oq.get_ep_name(), oq.get_library_path())
devs = [d for d in ort.get_ep_devices() if d.ep_name == oq.get_ep_name()]
print("QNN devices:", [(d.device.type, d.ep_vendor) for d in devs])
for strict in (True,):
    so = ort.SessionOptions()
    so.log_severity_level = 1
    if strict: so.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    npu = [d for d in devs if str(d.device.type).endswith("NPU")] or devs
    so.add_provider_for_devices(npu, {"backend_path": oq.get_qnn_htp_path(), "enable_htp_fp16_precision": "1", "soc_model": sys.argv[5], "htp_arch": sys.argv[6]})
    t = time.time()
    try:
        s = ort.InferenceSession(dst, sess_options=so)
        print(f"strict={strict}: session OK in {time.time()-t:.1f}s -> whole graph on QNN HTP")
        t = time.time(); z = s.run(None, {"frame": x})[0]
        print(f"  simulated run {time.time()-t:.1f}s, rel err vs fp32 %.4f" % (np.abs(z - ref).sum() / np.abs(ref).sum()))
    except Exception as e:
        print(f"strict={strict}: FAILED {str(e)[:400]}")
