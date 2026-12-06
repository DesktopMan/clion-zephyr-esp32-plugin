"""Writes a custom plugin repository file (updatePlugins.xml) for one plugin release.

Usage: update_plugins_xml.py <patched plugin.xml> <download url of the plugin zip> <output file>

The patched plugin.xml (build/tmp/patchPluginXml/plugin.xml) already has the version and the
since/until build that Gradle put into the zip, so the repository entry always matches it.
https://plugins.jetbrains.com/docs/intellij/custom-plugin-repository.html
"""
import sys
import xml.etree.ElementTree as ET

source, url, output = sys.argv[1:]
plugin = ET.parse(source).getroot()

entry = ET.Element("plugin", id=plugin.findtext("id"), url=url, version=plugin.findtext("version"))
ide = plugin.find("idea-version")
range_attrs = {k: v for k, v in ide.attrib.items() if k in ("since-build", "until-build") and v}
ET.SubElement(entry, "idea-version", range_attrs)
for tag in ("name", "vendor", "description", "change-notes"):
    element = plugin.find(tag)
    if element is not None:
        copy = ET.SubElement(entry, tag, element.attrib)
        copy.text = element.text

root = ET.Element("plugins")
root.append(entry)
ET.indent(root)
ET.ElementTree(root).write(output, encoding="UTF-8", xml_declaration=True)
