import { createElement, type ImgHTMLAttributes } from "react";

interface Props extends ImgHTMLAttributes<HTMLImageElement> {
  priority?: boolean;
  fill?: boolean;
}

export default function Image({ priority, fill, src, alt = "", ...rest }: Props) {
  void priority;
  void fill;
  return createElement("img", { src, alt, ...rest });
}
