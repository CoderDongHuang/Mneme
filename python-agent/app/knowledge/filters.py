"""Restrict both retrieval channels before ranking, including exact local search."""


class MetadataScope:
    def __init__(self, collection, where):
        self.collection = collection
        self.where = where

    def count(self):
        if hasattr(self.collection, "count"):
            try:
                return self.collection.count(where=self.where)
            except TypeError:
                pass
        return len(self.collection.get(where=self.where, include=[]).get("ids", []))

    def get(self, **kwargs):
        kwargs["where"] = {"$and": [self.where, kwargs["where"]]} if kwargs.get("where") else self.where
        return self.collection.get(**kwargs)

    def iter_batches(self, **kwargs):
        kwargs["where"] = {"$and": [self.where, kwargs["where"]]} if kwargs.get("where") else self.where
        if hasattr(self.collection, "iter_batches"):
            return self.collection.iter_batches(**kwargs)
        return iter([self.collection.get(**kwargs)])

    def query(self, **kwargs):
        kwargs["where"] = {"$and": [self.where, kwargs["where"]]} if kwargs.get("where") else self.where
        return self.collection.query(**kwargs)


class DocumentScope(MetadataScope):
    def __init__(self, collection, document_ids: list[str]):
        super().__init__(collection, {"document_id": {"$in": list(dict.fromkeys(document_ids))}})
