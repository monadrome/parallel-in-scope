import sys, collections, xml.etree.ElementTree as ET
for path in sys.argv[1:]:
    root = ET.parse(path).getroot()
    counts = collections.Counter(); rows = []
    for m in root.iter('mutation'):
        st = m.get('status'); cls = m.findtext('mutatedClass'); counts[st] += 1
        if st not in ('KILLED',):
            rows.append((st, cls.split('.')[-1], m.findtext('mutatedMethod'), m.findtext('lineNumber'), m.findtext('mutator').split('.')[-1], m.findtext('description')))
    print('==', path, dict(counts))
    for r in sorted(rows): print('  ', *r)
