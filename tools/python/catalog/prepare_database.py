"""Publish only the browser projection from the private maintenance database."""
import json
import sys

sys.dont_write_bytecode = True
from tools.python.catalog.catalog_work import publish
from tools.python.common.single_database import WORK_DATABASE


if __name__ == '__main__':
    print(json.dumps(publish(WORK_DATABASE), indent=2))
