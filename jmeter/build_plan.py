"""Build a JMeter plan without running it."""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("source", type=Path, help="Path to the source JMeter plan")
tree = ET.parse(parser.parse_args().source)
root = tree.getroot()


def prop(parent, name, value, kind="stringProp"):
    element = parent.find(f"*[@name='{name}']")
    if element is None:
        element = ET.SubElement(parent, kind, name=name)
    element.text = str(value)
    return element


test_plan = root.find(".//TestPlan")
test_plan.set("testname", "11号优惠券 - 1000个独立用户各抢购一次")
prop(test_plan, "TestPlan.comments", "1000线程，1秒启动，每人1次；CSV独立token；同步集合后抢购。仅手动启动。库存保持200。")
group = root.find(".//ThreadGroup")
group.set("testname", "1000用户并发抢购（每人1次）")
prop(group, "ThreadGroup.num_threads", 1000, "intProp")
prop(group, "ThreadGroup.ramp_time", 1, "intProp")
prop(group, "ThreadGroup.on_sample_error", "continue")
group_tree = root.find("./hashTree/hashTree/hashTree")
assert group_tree is not None
csv = ET.Element("CSVDataSet", guiclass="TestBeanGUI", testclass="CSVDataSet", testname="1000个独立用户及登录token", enabled="true")
for name, value in {"filename": "users-1000.csv", "fileEncoding": "UTF-8",
                    "variableNames": "userId,phone,nickName,token", "delimiter": ",", "shareMode": "shareMode.all"}.items():
    prop(csv, name, value)
for name, value in {"ignoreFirstLine": "true", "quotedData": "false", "recycle": "false", "stopThread": "true"}.items():
    prop(csv, name, value, "boolProp")
group_tree.insert(0, csv)
group_tree.insert(1, ET.Element("hashTree"))
sampler = root.find(".//HTTPSamplerProxy")
sampler.set("testname", "POST 抢购11号优惠券 - 用户${userId}")
for name, value in {"HTTPSampler.domain": "127.0.0.1", "HTTPSampler.port": "8081", "HTTPSampler.path": "/voucher-order/seckill/11",
                    "HTTPSampler.method": "POST", "HTTPSampler.connect_timeout": "10000", "HTTPSampler.response_timeout": "30000"}.items():
    prop(sampler, name, value)
prop(sampler, "HTTPSampler.follow_redirects", "false", "boolProp")
header = root.find(".//HeaderManager")
prop(header.find("./collectionProp/elementProp"), "Header.value", "${token}")
assertion = root.find(".//JSONPathAssertion")
assertion.set("testname", "业务成功断言 success=true")
prop(assertion, "JSON_PATH", "$.success")
prop(assertion, "EXPECTED_VALUE", "true")
prop(assertion, "JSONVALIDATION", "true", "boolProp")
prop(assertion, "ISREGEX", "false", "boolProp")
sampler_tree = group_tree[list(group_tree).index(sampler) + 1]
timer = ET.SubElement(sampler_tree, "SyncTimer", guiclass="TestBeanGUI", testclass="SyncTimer", testname="集合1000个用户同时抢购", enabled="true")
prop(timer, "groupSize", 1000, "intProp")
prop(timer, "timeoutInMs", 10000, "longProp")
ET.SubElement(sampler_tree, "hashTree")
for collector in root.findall(".//ResultCollector"):
    if collector.get("guiclass") == "ViewResultsFullVisualizer":
        collector.set("enabled", "false")
        collector.set("testname", "查看结果树（按需启用）")
    else:
        prop(collector, "filename", "voucher11-results.jtl")
ET.indent(tree, space="  ")
output = HERE / "voucher11-1000-users.jmx"
tree.write(output, encoding="UTF-8", xml_declaration=True)
assert len(root.findall(".//HTTPSamplerProxy")) == 1
assert root.find(".//stringProp[@name='Header.value']").text == "${token}"
print(output)
