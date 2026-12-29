"""Prints where the first element with a matching text is on a screen saved by uiautomator."""
import re
import sys
from xml.etree import ElementTree

for node in ElementTree.parse(sys.argv[1]).iter('node'):
    if any(re.search(sys.argv[2], node.get(key) or '') for key in ('text', 'content-desc')):
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
