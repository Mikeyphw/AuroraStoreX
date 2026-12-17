# SPDX-License-Identifier: GPL-3.0-or-later
"""End-to-end M01 verification of all committed profiles and durable exports."""
from pathlib import Path
import tempfile
from . import apply, export, gitstore as g, manifest as m, profiles, upstream


def qualify(source, catalog_commit):
    """Two independent exact replays and standalone checkouts per named/builtin profile.

    Does not build Android, accept a prospective upstream, or publish anything.
    """
    cat=apply.read_catalog(source,catalog_commit); lock=cat['lock']; upstream.verify(source,lock)
    results={}
    with tempfile.TemporaryDirectory(prefix='aurx-qualification-') as tmp:
        for number,(name,selected) in enumerate(profiles.qualification_selections(cat['manifest']['groups'],cat['order'],cat['profiles']).items()):
            selection=dict(profile='upstream-only',include=selected)
            first=Path(tmp)/f'{number}-first'; second=Path(tmp)/f'{number}-second'
            with apply.candidate(source,catalog_commit,**selection) as (store,a):
                one=export.export(store,a['base'],a['tree'],first)
            # First candidate store is gone. Validate the standalone output alone.
            standalone=export.verify_checkout(first,a['base'],a['tree'])
            with apply.candidate(source,catalog_commit,**selection) as (store,b):
                two=export.export(store,b['base'],b['tree'],second)
            m.require(a==b,'Non-deterministic replay evidence: '+name)
            m.require(one['commit']==two['commit']==standalone['commit'],'Non-deterministic checkout: '+name)
            m.require(export.export(Path(tmp)/'removed-source',a['base'],a['tree'],first)['status']=='REUSED','Standalone export reuse failed')
            results[name]=dict(tree=a['tree'],commit=one['commit'],selected=a['selected'],status='VERIFIED')
    return dict(status='LOCALLY_VERIFIED',catalog=catalog_commit,upstream=lock['commit'],profiles=results,android_build='NOT_RUN',hosted='NOT_RUN')
