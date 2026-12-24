"""南京林业大学各校园子系统适配器。"""

from .badminton import BadmintonAdapter
from .base import CampusAdapter
from .bus import BusAdapter
from .ehall import EhallAdapter
from .icard import IcardAdapter
from .jwxt import JwxtAdapter
from .library import LibraryAdapter
from .zhxg import ZhxgAdapter

__all__ = [
    "CampusAdapter",
    "JwxtAdapter",
    "EhallAdapter",
    "ZhxgAdapter",
    "LibraryAdapter",
    "IcardAdapter",
    "BadmintonAdapter",
    "BusAdapter",
]
