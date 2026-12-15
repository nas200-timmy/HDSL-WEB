import tailwindcss from "@tailwindcss/postcss";
import colorMix from "@csstools/postcss-color-mix-function";
import oklab from "@csstools/postcss-oklab-function";

export default {
  plugins: [
    tailwindcss(),
    colorMix({ preserve: true }),
    oklab({ preserve: true }),
  ],
};
